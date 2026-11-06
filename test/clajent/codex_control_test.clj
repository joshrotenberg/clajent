(ns clajent.codex-control-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-turn-test :as turns]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as turn]))

(defn start! [conn ref]
  (let [op (turn/start! conn ref "fixture turn")]
    (is (= :started (:status (deref (:started op) 2000 ::stuck))))
    op))

(defn fixture-request! [conn method]
  (is (= :ok (:status (deref (:reply (connection/request! conn method {})) 2000 ::stuck)))))

(defn controls [cwd]
  (filterv #(#{"turn/steer" "turn/interrupt"} (get % "method")) (peer/seen cwd)))

(deftest steer-and-interrupt-acknowledgments-are-not-terminal-results
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]}]
    (let [ref (turns/create! conn cwd) op (start! conn ref)
          prompt "λ\n$(literal)"
          steer (turn/steer! conn op prompt)
          accepted (deref (:result steer) 2000 ::stuck)]
      (is (= :written (:status @(:written steer))))
      (is (= :ok (:status @(:reply steer))))
      (is (= :acknowledged (:status accepted)))
      (is (= "turn-1" (:turn-id accepted)))
      (is (= true (get-in accepted [:native "result" "extra" "kept"])))
      (is (= {"threadId" (:id ref) "expectedTurnId" "turn-1"
              "input" [{"type" "text" "text" prompt}]}
             (get (first (controls cwd)) "params")))
      (is (= ::waiting (deref (:result op) 30 ::waiting)))
      (let [interrupt (turn/interrupt! conn op)]
        (is (= :acknowledged (:status (deref (:result interrupt) 2000 ::stuck))))
        (is (= {"threadId" (:id ref) "turnId" "turn-1"} (get (last (controls cwd)) "params")))
        (is (= ::waiting (deref (:result op) 30 ::waiting)))
        (is (= :running (:phase (turn/snapshot op))))
        (fixture-request! conn "fixture/complete")
        (let [result (deref (:result op) 2000 ::stuck)]
          (is (= :interrupted (:status result)))
          (is (= "Part two" (:text result))))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (true? (fixture/fixture-alive? cwd)))))))

(deftest starting-invalid-cross-connection-and-settled-targets-never-send-controls
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "preack-gated"}]}]
    (let [ref (turns/create! conn cwd) op (turn/start! conn ref "run")]
      (fixture/wait-file! cwd "before-turn-ack")
      (is (= :turn-not-active (:reason (turns/cause #(turn/steer! conn op "more")))))
      (is (= :turn-not-active (:reason (turns/cause #(turn/interrupt! conn op)))))
      (is (empty? (controls cwd)))
      (spit (io/file cwd "start-release") "")
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (is (= :turn-not-active (:reason (turns/cause #(turn/steer! conn op "late")))))
      (is (= :turn-not-active (:reason (turns/cause #(turn/interrupt! conn op)))))
      (is (empty? (controls cwd)))))
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]}]
    (let [ref (turns/create! conn cwd) op (start! conn ref)]
      (doseq [prompt [nil "" "  " "\u0000"]]
        (is (= :prompt (:reason (turns/cause #(turn/steer! conn op prompt))))))
      (peer/with-peer [other other-cwd {}]
        (peer/init! other other-cwd)
        (is (= :wrong-connection (:reason (turns/cause #(turn/steer! other op "more")))))
        (is (= :wrong-connection (:reason (turns/cause #(turn/interrupt! other op)))))
        (is (empty? (controls other-cwd))))
      (is (empty? (controls cwd)))
      (fixture-request! conn "fixture/complete")
      (is (= :completed (:status (deref (:result op) 2000 ::stuck)))))))

(deftest control-errors-retain-native-evidence-without-failing-the-turn-or-retry
  (doseq [[method settings kind]
          [[:steer {"mode" "rpc-error"} :rpc]
           [:interrupt {"mode" "rpc-error"} :rpc]
           [:steer {"mode" "invalid-reply"} :protocol]
           [:interrupt {"mode" "invalid-reply" "reply" nil} :protocol]]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]
                              "control_cases" [settings {}]}]
      (let [ref (turns/create! conn cwd) op (start! conn ref)
            control (if (= method :steer) (turn/steer! conn op "more") (turn/interrupt! conn op))
            result (deref (:result control) 2000 ::stuck)]
        (is (= :failed (:status result)))
        (is (= kind (get-in result [:error :kind])))
        (is (map? (:native result)))
        (when (= kind :rpc)
          (is (= -32001 (get-in result [:error :rpc-error "code"])))
          (is (= true (get-in result [:error :rpc-error "data" "kept"]))))
        (is (= 1 (count (controls cwd))))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (= ::waiting (deref (:result op) 20 ::waiting)))
        (is (= :acknowledged (:status (deref (:result (turn/steer! conn op "again")) 2000 ::stuck))))
        (fixture-request! conn "fixture/complete")
        (is (#{:completed :interrupted} (:status (deref (:result op) 2000 ::stuck))))))))

(deftest terminal-before-control-ack-does-not-rebind-late-replies-to-the-next-turn
  (doseq [method [:steer :interrupt]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]
                              "control_cases" [{"mode" "terminal-first"}]}]
      (let [ref (turns/create! conn cwd) op (start! conn ref)
            control (if (= method :steer) (turn/steer! conn op "more") (turn/interrupt! conn op))
            terminal (deref (:result op) 2000 ::stuck)]
        (is (= (if (= method :steer) :completed :interrupted) (:status terminal)))
        (is (= ::waiting (deref (:result control) 20 ::waiting)))
        (let [next-op (start! conn ref)]
          (is (= "turn-2" (:turn-id @(:started next-op))))
          (fixture-request! conn "fixture/release-controls")
          (let [ack (deref (:result control) 2000 ::stuck)]
            (is (= :acknowledged (:status ack)))
            (is (= "turn-1" (:turn-id ack)))
            (is (= ack @(:result control))))
          (is (= :turn-not-active (:reason (turns/cause #(turn/interrupt! conn op)))))
          (is (= ::waiting (deref (:result next-op) 20 ::waiting)))
          (is (= 1 (count (controls cwd))))
          (fixture-request! conn "fixture/complete")
          (is (= :completed (:status (deref (:result next-op) 2000 ::stuck)))))))))

(deftest eof-resolves-pending-control-and-turn-without-interrupt-fallback
  (doseq [method [:steer :interrupt]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]
                              "control_cases" [{"mode" "eof"}]}]
      (let [ref (turns/create! conn cwd) op (start! conn ref)
            control (if (= method :steer) (turn/steer! conn op "more") (turn/interrupt! conn op))
            result (deref (:result control) 2000 ::stuck)]
        (is (= :closed (:status result)))
        (is (= :eof (get-in result [:error :reason])))
        (is (= :closed (:status (deref (:result op) 2000 ::stuck))))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (= 1 (count (controls cwd))))
        (is (false? (fixture/fixture-alive? cwd)))))))

(deftest settlement-during-control-encoding-rejects-before-queue-admission
  (doseq [method [:steer :interrupt]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]}]
      (let [ref (turns/create! conn cwd) op (start! conn ref)
            entered (promise) release (promise) original json/write-str
            native-method (if (= method :steer) "turn/steer" "turn/interrupt")]
        (with-redefs [json/write-str (fn [value & args]
                                      (when (= native-method (get value "method"))
                                        (deliver entered true) @release)
                                      (apply original value args))]
          (let [task (future (turns/cause #(if (= method :steer)
                                          (turn/steer! conn op "more") (turn/interrupt! conn op))))]
            (try
              (is (= true (deref entered 1000 ::stuck)))
              (is (map? (deref (future (connection/snapshot conn)) 500 ::stuck)))
              (fixture-request! conn "fixture/complete")
              (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
              (let [next-op (start! conn ref)]
                (deliver release true)
                (is (= :turn-not-active (:reason (deref task 2000 ::stuck))))
                (is (empty? (controls cwd)))
                (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
                (is (= :ready (:phase (connection/snapshot conn))))
                (fixture-request! conn "fixture/complete")
                (is (= :completed (:status (deref (:result next-op) 2000 ::stuck)))))
              (finally (deliver release true)))))))))

(deftest close-stays-responsive-during-control-encoding
  (doseq [method [:steer :interrupt]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]}]
      (let [ref (turns/create! conn cwd) op (start! conn ref)
            entered (promise) release (promise) original json/write-str
            native-method (if (= method :steer) "turn/steer" "turn/interrupt")]
        (with-redefs [json/write-str (fn [value & args]
                                      (when (= native-method (get value "method"))
                                        (deliver entered true) @release)
                                      (apply original value args))]
          (let [task (future (turns/cause #(if (= method :steer)
                                          (turn/steer! conn op "more") (turn/interrupt! conn op))))]
            (try
              (is (= true (deref entered 1000 ::stuck)))
              (is (= true (deref (future (connection/close! conn)) 500 ::stuck)))
              (is (= :closed (:status (deref (:result op) 2000 ::stuck))))
              (deliver release true)
              (is (= :local-close (:reason (deref task 2000 ::stuck))))
              (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
              (is (empty? (controls cwd)))
              (is (false? (fixture/fixture-alive? cwd)))
              (finally (deliver release true)))))))))
