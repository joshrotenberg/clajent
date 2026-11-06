(ns clajent.claude-control-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.claude-duplex-test :as peer]
            [clajent.claude-turn-test :as turns]
            [clajent.process-test :as fixture]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.claude-duplex :as duplex]
            [clajent.internal.claude-turn :as turn]))

(defn start! [conn cwd]
  (.delete (io/file cwd "controlled-ready"))
  (let [op (turn/start! conn "fixture turn")]
    (fixture/wait-file! cwd "controlled-ready")
    (is (= "synthetic-session" (:id (deref (:session op) 2000 ::stuck))))
    (loop [n 0]
      (when-not (= :running (:phase (turn/snapshot op)))
        (when (> n 300) (throw (ex-info "Turn running gate not reached" {})))
        (Thread/sleep 5) (recur (inc n))))
    op))

(defn finish! [cwd] (spit (io/file cwd "finish-turn") ""))
(defn controls [cwd] (filterv #(= "control_request" (get % "type")) (turns/seen cwd)))

(deftest native-acknowledgment-is-separate-from-terminal-outcome
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled"}]
                            "control_cases" [{"mode" "duplicate"}]} false]
    (let [op (start! conn cwd) control (turn/interrupt! conn op)
          ack (deref (:result control) 2000 ::stuck)]
      (is (= :written (:status (deref (:written control) 2000 ::stuck))))
      (is (= :ok (:status @(:reply control))))
      (is (= :acknowledged (:status ack)))
      (is (= 0 (:turn-index ack)))
      (is (= "synthetic-session" (get-in ack [:session :id])))
      (is (= {"type" "control_request" "request_id" (:request-id ack)
              "request" {"subtype" "interrupt"}} (first (controls cwd))))
      (is (= true (get-in ack [:native "response" "response" "kept"])))
      (is (not (contains? (:native ack) "parent_tool_use_id")))
      (is (= ::waiting (deref (:result op) 30 ::waiting)))
      (is (= :running (:phase (turn/snapshot op))))
      (finish! cwd)
      (let [result (deref (:result op) 2000 ::stuck)
            frames (loop [xs []]
                     (if-let [frame (turn/next-message! op 10)] (recur (conj xs frame)) xs))]
        ;; Native cancellation is an error result; do not infer its cause/status.
        (is (= :failed (:status result)))
        (is (= "error_during_execution" (get-in result [:native :terminal "subtype"])))
        (is (some #(= "foreign-control" (:id %)) frames))
        (is (some #(= "child-tool" (get-in % [:native "parent_tool_use_id"])) frames))
        (is (some #(and (= (:id control) (:id %))
                        (nil? (get-in % [:native "parent_tool_use_id"]))) frames)))
      (is (= 0 (get-in (duplex/snapshot conn) [:controls :pending-count])))
      (is (false? (get-in (duplex/snapshot conn) [:controls :uncertain?])))
      (is (true? (fixture/fixture-alive? cwd)))
      (is (= ack @(:result control))))))

(deftest terminal-before-ack-blocks-managed-and-raw-handover
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled"}]
                            "control_cases" [{"mode" "terminal-first"}]} false]
    (let [op (start! conn cwd) control (turn/interrupt! conn op)
          terminal (deref (:result op) 2000 ::stuck)
          frozen (turn/snapshot op)]
      (is (= :failed (:status terminal)))
      (is (= ::waiting (deref (:result control) 30 ::waiting)))
      (is (= 1 (get-in (duplex/snapshot conn) [:controls :pending-count])))
      (is (= :interrupt-pending (:reason (peer/cause #(turn/start! conn "too soon")))))
      (is (= :interrupt-pending (:reason (peer/cause #(duplex/write! conn {"type" "user"})))))
      (is (= :turn-not-active (:reason (peer/cause #(turn/interrupt! conn op)))))
      (is (= 2 (count (turns/seen cwd))))
      (spit (io/file cwd "release-ack") "")
      (let [ack (deref (:result control) 2000 ::stuck)]
        (is (= :acknowledged (:status ack)))
        (is (= 0 (:turn-index ack)))
        (is (= frozen (turn/snapshot op))))
      (let [next-op (start! conn cwd)]
        (is (= 1 (:turn-index (turn/snapshot next-op))))
        (finish! cwd)
        (is (= :completed (:status (deref (:result next-op) 2000 ::stuck))))
        (is (= 1 (count (controls cwd))))))))

(deftest native-error-preserves-payload-and-keeps-current-turn-running
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled"}]
                            "control_cases" [{"mode" "error" "error" {"message" "refused" "detail" nil}}]} false]
    (let [op (start! conn cwd) control (turn/interrupt! conn op)
          result (deref (:result control) 2000 ::stuck)]
      (is (= :failed (:status result)))
      (is (= :interrupt-rejected (get-in result [:error :reason])))
      (is (= {"message" "refused" "detail" nil} (get-in result [:error :native-error])))
      (is (= ::waiting (deref (:result op) 30 ::waiting)))
      (is (true? (fixture/fixture-alive? cwd)))
      (is (= 0 (get-in (duplex/snapshot conn) [:controls :pending-count])))
      (finish! cwd)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (let [next-op (start! conn cwd)]
        (finish! cwd)
        (is (= :completed (:status (deref (:result next-op) 2000 ::stuck)))))
      (is (= 1 (count (controls cwd)))))))

(deftest unknown-matching-response-blocks-reuse-without-host-kill-fallback
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled"}]
                            "control_cases" [{"mode" "unknown"}]} false]
    (let [op (start! conn cwd) result (deref (:result (turn/interrupt! conn op)) 2000 ::stuck)]
      (is (= :failed (:status result)))
      (is (= :invalid-control-response (get-in result [:error :reason])))
      (is (true? (get-in (duplex/snapshot conn) [:controls :uncertain?])))
      (is (true? (fixture/fixture-alive? cwd)))
      (finish! cwd)
      (is (= :failed (:status (deref (:result op) 2000 ::stuck))))
      (is (= :interrupt-uncertain (:reason (peer/cause #(turn/start! conn "unsafe reuse")))))
      (is (= :interrupt-uncertain (:reason (peer/cause #(duplex/write! conn {"type" "user"})))))
      (is (= 1 (count (controls cwd)))))))

(deftest closure-resolves-pending-interrupt-and-active-turn
  (doseq [[mode reason] [["eof" :eof] ["malformed" :invalid-control-response]]]
    (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled"}]
                              "control_cases" [{"mode" mode}]} false]
      (let [op (start! conn cwd) control (turn/interrupt! conn op)
            result (deref (:result control) 2000 ::stuck)]
        (is (= :closed (:status result)))
        (is (= reason (get-in result [:error :reason])))
        (is (= :closed (:status (deref (:result op) 2000 ::stuck))))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (= 0 (get-in (duplex/snapshot conn) [:controls :pending-count])))
        (is (false? (fixture/fixture-alive? cwd)))
        (is (= 1 (count (controls cwd))))))))

(deftest invalid-targets-and-settlement-during-encoding-never-send-interrupt
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled"}]} false]
    (let [op (start! conn cwd)]
      (peer/with-peer [other other-cwd {} false]
        (is (= :wrong-connection (:reason (peer/cause #(turn/interrupt! other op))))))
      (is (= :wrong-connection (:reason (peer/cause #(turn/interrupt! {:transport :codex-app-server} op)))))
      (let [entered (promise) release (promise) original json/write-str]
        (with-redefs [json/write-str (fn [value & args]
                                      (when (= "control_request" (get value "type"))
                                        (deliver entered true) @release)
                                      (apply original value args))]
          (let [task (future (peer/cause #(turn/interrupt! conn op)))]
            (try
              (is (= true (deref entered 1000 ::stuck)))
              (is (map? (deref (future (duplex/snapshot conn)) 500 ::stuck)))
              (is (= :interrupt-pending (:reason (peer/cause #(turn/interrupt! conn op)))))
              (finish! cwd)
              (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
              (deliver release true)
              (is (= :turn-not-active (:reason (deref task 2000 ::stuck))))
              (is (= 0 (get-in (duplex/snapshot conn) [:controls :pending-count])))
              (is (empty? (controls cwd)))
              (let [next-op (start! conn cwd)]
                (finish! cwd)
                (is (= :completed (:status (deref (:result next-op) 2000 ::stuck)))))
              (finally (deliver release true)))))))))

(deftest close-during-control-encoding-is-responsive-and-does-not-send
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled"}]} false]
    (let [op (start! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "control_request" (get value "type"))
                                      (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (peer/cause #(turn/interrupt! conn op)))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (= true (deref (future (duplex/close! conn)) 500 ::stuck)))
            (deliver release true)
            (is (= :local-close (:reason (deref task 2000 ::stuck))))
            (is (= :closed (:status (deref (:result op) 2000 ::stuck))))
            (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
            (is (empty? (controls cwd)))
            (is (false? (fixture/fixture-alive? cwd)))
            (finally (deliver release true))))))))

(deftest starting-turn-rejects-interrupt-before-control-registration
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "controlled"}]} false]
    (let [flush (promise) actual (atom nil) original stdio/send!]
      (with-redefs [stdio/send! (fn [connection envelope admit!]
                                 (let [write (original connection envelope admit!)]
                                   (if (= "user" (get envelope "type"))
                                     (do (reset! actual write) flush) write)))]
        (let [op (turn/start! conn "early input")]
          (try
            (fixture/wait-file! cwd "controlled-ready")
            (is (= :starting (:phase (turn/snapshot op))))
            (is (= :turn-not-active (:reason (peer/cause #(turn/interrupt! conn op)))))
            (is (= 0 (get-in (duplex/snapshot conn) [:controls :pending-count])))
            (is (empty? (controls cwd)))
            (is (= ::waiting (deref (:result op) 20 ::waiting)))
            (deliver flush (deref @actual 2000 ::stuck))
            (finish! cwd)
            (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
            (is (= :turn-not-active (:reason (peer/cause #(turn/interrupt! conn op)))))
            (finally (deliver flush {:status :closed :error {:kind :cancelled :reason :test-cleanup}}))))))))
