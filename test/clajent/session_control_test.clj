(ns clajent.session-control-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clajent.turn-request-test :as fixtures]
            [clajent.session-turn-test :as turns]
            [clajent.session-result-test :as result-fixture]
            [clajent.process-test :as process-fixture]
            [clajent.internal.session :as session]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as codex]
            [clajent.internal.claude-turn :as claude]))

(defn controls [provider cwd]
  (filterv #(if (= provider :claude) (= "control_request" (get % "type"))
                (= "turn/interrupt" (get % "method"))) (turns/seen cwd)))
(defn finish! [provider conn cwd]
  (if (= provider :claude) (spit (io/file cwd "finish-turn") "")
      (is (= :ok (:status (deref (:reply (connection/request! conn "fixture/complete" {})) 2000 ::stuck))))))
(defn release-ack! [provider conn cwd]
  (if (= provider :claude) (spit (io/file cwd "release-ack") "")
      (is (= :ok (:status (deref (:reply (connection/request! conn "fixture/release-controls" {})) 2000 ::stuck))))))
(defn start-active! [provider h cwd]
  (let [start (case provider :claude claude/start! :codex codex/start!) captured (atom nil)
        capture (fn [& args] (let [op (apply start args)] (reset! captured op) op))
        turn (with-redefs [claude/start! (if (= provider :claude) capture claude/start!)
                          codex/start! (if (= provider :codex) capture codex/start!)]
               (session/start-turn! h {:prompt "fixture active"}))]
    (when (= provider :claude) (process-fixture/wait-file! cwd "controlled-ready"))
    (loop [n 0]
      (let [state ((case provider :claude claude/snapshot :codex codex/snapshot) @captured)]
        (when-not (and (= :running (:phase state)) (not (str/blank? (:text-preview state))))
          (when (> n 400) (throw (ex-info "Active partial did not arrive" {})))
          (Thread/sleep 5) (recur (inc n)))))
    [turn @captured]))

(deftest owned-interrupt-retains-original-signals-and-requires-separate-root-settlement
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "controlled"} {}]} false]
      (let [[turn native-turn] (start-active! provider h cwd)
            native-interrupt (case provider :claude claude/interrupt! :codex codex/interrupt!)
            captured (atom nil) targets (atom [])
            capture (fn [& args] (swap! targets conj args) (let [c (apply native-interrupt args)] (reset! captured c) c))
            control (with-redefs [claude/interrupt! (if (= provider :claude) capture claude/interrupt!)
                                  codex/interrupt! (if (= provider :codex) capture codex/interrupt!)]
                      (session/interrupt! turn))
            view (session/control-signals control) signals (:native view)
            ack (deref (:acknowledgment signals) 2000 ::stuck)]
        (is (= provider (:provider view)))
        (is (= :interrupt (:action view)))
        (is (= 1 (count @targets)))
        (is (identical? conn (ffirst @targets)))
        (is (identical? native-turn (second (first @targets))))
        (doseq [[common native] [[:written :written] [:reply :reply] [:acknowledgment :result]]]
          (is (identical? (get @captured native) (get signals common))))
        (result-fixture/no-new-effects (is (= view (session/control-signals control))))
        (is (= :written (:status (deref (:written signals) 2000 ::stuck))))
        (is (= :acknowledged (:status ack)))
        (is (= :pending (:status (session/await-turn turn 10))))
        (is (= 1 (count (controls provider cwd))))
        (is (= 1 (count (turns/inputs provider cwd))))
        (let [wire (first (controls provider cwd))]
          (if (= provider :claude)
            (do (is (= {"type" "control_request" "request_id" (:request-id ack) "request" {"subtype" "interrupt"}} wire))
                (is (= 0 (:turn-index ack)))
                (is (= "synthetic-session" (get-in ack [:session :id]))))
            (do (is (= {"threadId" (get-in native-turn [:thread :id]) "turnId" "turn-1"} (get wire "params")))
                (is (= "turn-1" (:turn-id ack))))))
        (finish! provider conn cwd)
        (let [root (session/await-turn turn 2000)
              reuse (session/start-turn! h {:prompt "explicit reuse"}) next-root (session/await-turn reuse 2000)]
          (is (= (case provider :claude :failed :codex :interrupted) (:status root)))
          (is (nil? (:answer root)))
          (is (= :completed (:status next-root)))
          (is (= ack @(get-in (session/control-signals control) [:native :acknowledgment])))
          (is (= root (session/await-turn turn 1)))
          (is (= 2 (count (turns/inputs provider cwd)))))))))

(deftest terminal-before-ack-keeps-late-control-scoped-to-original-turn
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "controlled"} {}]
                                                "control_cases" [{"mode" "terminal-first"}]} false]
      (let [[turn _] (start-active! provider h cwd) control (session/interrupt! turn)
            ack (get-in (session/control-signals control) [:native :acknowledgment])
            root (session/await-turn turn 2000)]
        (is (= (case provider :claude :failed :codex :interrupted) (:status root)))
        (is (= ::pending (deref ack 10 ::pending)))
        (is (= :turn-not-active (:reason (turns/error #(session/interrupt! turn)))))
        (let [reuse (when (= provider :codex) (session/start-turn! h {:prompt "reuse before late ack"}))]
          (when (= provider :claude)
            (is (= :interrupt-pending (:reason (turns/error #(session/start-turn! h {:prompt "too early"}))))))
          (release-ack! provider conn cwd)
          (let [accepted (deref ack 2000 ::stuck)]
            (is (= :acknowledged (:status accepted)))
            (is (= (case provider :claude 0 :codex "turn-1")
                   (get accepted (case provider :claude :turn-index :codex :turn-id)))))
          (is (= :completed (:status (session/await-turn (or reuse (session/start-turn! h {:prompt "reuse"})) 2000))))
          (is (= 1 (count (controls provider cwd)))))))))

(deftest rejected-and-invalid-control-replies-do-not-become-root-completion
  (doseq [[provider control-case] [[:claude {"mode" "error"}] [:claude {"mode" "unknown"}]
                                  [:codex {"mode" "rpc-error"}] [:codex {"mode" "invalid-reply" "reply" nil}]]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "controlled"}]
                                                "control_cases" [control-case]} false]
      (let [[turn _] (start-active! provider h cwd) control (session/interrupt! turn)
            receipt (deref (get-in (session/control-signals control) [:native :acknowledgment]) 2000 ::stuck)]
        (is (= :failed (:status receipt)))
        (is (= :pending (:status (session/await-turn turn 10))))
        (is (true? (:alive? (:connection (session/snapshot h)))))
        (is (= 1 (count (controls provider cwd))))
        (finish! provider conn cwd)
        (is (contains? #{:completed :failed :interrupted} (:status (session/await-turn turn 2000))))
        (when (= "unknown" (get control-case "mode"))
          (is (= :interrupt-uncertain (:reason (turns/error #(session/start-turn! h {:prompt "unsafe reuse"}))))))))))

(deftest early-completed-starting-and-closed-turns-do-not-send-controls
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true} false]
      (let [turn (session/start-turn! h {:prompt "finish"})]
        (is (= :completed (:status (session/await-turn turn 2000))))
        (is (= :turn-not-active (:reason (turns/error #(session/interrupt! turn)))))
        (is (empty? (controls provider cwd)))
        (session/close! h)
        (is (= :turn-not-active (:reason (turns/error #(session/interrupt! turn)))))
        (is (empty? (controls provider cwd))))))
  (fixtures/with-session [h conn cwd :codex {"turn_cases" [{"mode" "preack-gated"}]} false]
    (let [turn (session/start-turn! h {:prompt "waiting for ack"})]
      (process-fixture/wait-file! cwd "before-turn-ack")
      (is (= :turn-not-active (:reason (turns/error #(session/interrupt! turn)))))
      (is (empty? (controls :codex cwd)))
      (spit (io/file cwd "start-release") "")
      (is (= :completed (:status (session/await-turn turn 2000)))))))

(deftest eof-closes-both-native-receipt-and-root-without-host-fallback
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "controlled"}]
                                                "control_cases" [{"mode" "eof"}]} false]
      (let [[turn _] (start-active! provider h cwd) control (session/interrupt! turn)]
        (is (= :closed (:status (deref (get-in (session/control-signals control) [:native :acknowledgment]) 2000 ::stuck))))
        (is (= :closed (:status (session/await-turn turn 2000))))
        (is (= :closed (:status (session/close! h))))
        (is (= 1 (count (controls provider cwd))))))))

(deftest settlement-during-native-encoding-rechecks-before-write
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "controlled"}]} false]
      (let [[turn _] (start-active! provider h cwd) entered (promise) release (promise) encode json/write-str]
        (with-redefs [json/write-str (fn [value & args]
                                     (when (or (= "turn/interrupt" (get value "method")) (= "control_request" (get value "type")))
                                       (deliver entered true) @release)
                                     (apply encode value args))]
          (let [task (future (turns/error #(session/interrupt! turn)))]
            (try
              (is (= true (deref entered 1000 ::stuck)))
              (finish! provider conn cwd)
              (is (= :completed (:status (session/await-turn turn 2000))))
              (deliver release true)
              (is (= :turn-not-active (:reason (deref task 2000 ::stuck))))
              (is (empty? (controls provider cwd)))
              (finally (deliver release true)))))))))

(deftest wrong-resources-and-unexpected-native-exceptions-are-bounded
  (doseq [value [nil {} {:native {:result (promise)}}]]
    (is (= [:turn] (:path (turns/error #(session/interrupt! value)))))
    (is (= [:control] (:path (turns/error #(session/control-signals value))))))
  (fixtures/with-session [h conn cwd :codex {} false]
    (let [turn (session/start-turn! h {:prompt "finish"}) secret (apply str (repeat 10000 "private"))]
      (session/await-turn turn 2000)
      (doseq [t [(RuntimeException. secret) (ex-info secret {:kind :rpc :rpc-error {"code" -32001 "message" secret} :handle h})]]
        (let [calls (atom 0)
              cause (with-redefs [codex/interrupt! (fn [& _] (swap! calls inc) (throw t))
                                  stdio/close! (fn [& _] (throw (AssertionError. "No automatic close")))]
                      (turns/error #(session/interrupt! turn)))]
          (is (= 1 @calls))
          (is (= :interrupt (:stage cause)))
          (is (= :unknown (:native-effects cause)))
          (is (= :interrupt (:reason cause)))
          (is (not (str/includes? (pr-str cause) secret)))
          (is (< (count (pr-str cause)) 220))
          (is (empty? (controls :codex cwd))))))))

(deftest plain-receipts-retain-request-domains-without-root-promotion
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "controlled"} {}]
                                                "control_cases" [{"mode" "terminal-first"}]} false]
      (let [[turn _] (start-active! provider h cwd) control (session/interrupt! turn)
            expected {:provider provider :transport (case provider :claude :claude-duplex :codex :codex-app-server)
                      :action :interrupt :status :pending :wait-status :expired}]
        (is (= expected (session/await-control control 10)))
        (is (contains? #{:failed :interrupted} (:status (session/await-turn turn 2000))))
        (release-ack! provider conn cwd)
        (let [receipt (session/await-control control 2000)
              raw @(get-in (session/control-signals control) [:native :acknowledgment])]
          (is (= :acknowledged (:status receipt)))
          (is (= (:request-id raw) (get-in receipt [:request-id :id])))
          (is ((case provider :claude string? :codex integer?) (get-in receipt [:request-id :id])))
          (is (nil? (:error receipt)))
          (is (not (contains? receipt :answer)))
          (is (not (contains? receipt :native)))
          (is (= :completed (:status (session/await-turn (session/start-turn! h {:prompt "reuse"}) 2000))))
          (is (= receipt (session/await-control control 1)))
          (is (= (case provider :claude 0 :codex "turn-1")
                 (get-in receipt (case provider :claude [:identity :local-turn-index]
                                                   :codex [:identity :native-turn-id :id])))))))))

(deftest failed-and-closed-plain-receipts-stay-distinct-from-root-status
  (doseq [[provider mode expected reason] [[:claude "error" :failed :interrupt-rejected]
                                          [:codex "rpc-error" :failed :turn-control]
                                          [:claude "eof" :closed :eof] [:codex "eof" :closed :eof]]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "controlled"}]
                                                "control_cases" [{"mode" mode}]} false]
      (let [[turn _] (start-active! provider h cwd) r (session/await-control (session/interrupt! turn) 2000)]
        (is (= expected (:status r)))
        (is (= reason (get-in r [:error :reason])))
        (is (not (contains? (:error r) :native-error)))
        (if (= expected :failed)
          (do (is (= :pending (:status (session/await-turn turn 10)))) (finish! provider conn cwd))
          (is (= :closed (:status (session/await-turn turn 2000)))))))))

(deftest control-waits-use-only-receipt-and-reject-invalid-budgets
  (fixtures/with-session [h conn cwd :codex {} false]
    (let [turn (session/start-turn! h {:prompt "finish"}) receipt (promise)
          control (with-redefs [codex/interrupt! (fn [& _] {:result receipt :reply (doto (promise) (deliver {:status :ok}))
                                                            :written (doto (promise) (deliver {:status :written}))})]
                    (session/interrupt! turn))]
      (is (= :completed (:status (session/await-turn turn 2000))))
      (result-fixture/no-new-effects
        (is (= :pending (:status (session/await-control control 1))))
        (doseq [budget [nil false 0 -1 1.5 (inc (bigint Integer/MAX_VALUE))]]
          (is (= [:timeout-ms] (:path (turns/error #(session/await-control control budget)))))))
      (doseq [[id expected] [[nil :unknown] ["exact λ" :known] [42 :known]
                            [(apply str (repeat 1025 "λ")) :withheld] [(inc (bigint Long/MAX_VALUE)) :withheld]]]
        (let [p (doto (promise) (deliver {:status :acknowledged :request-id id :turn-id "old-turn"}))
              c (with-redefs [codex/interrupt! (fn [& _] {:result p})] (session/interrupt! turn))
              r (session/await-control c 1)]
          (is (= expected (get-in r [:request-id :status])))
          (when (= expected :known) (is (= id (get-in r [:request-id :id])))))))))

(deftest malformed-receipts-and-unknown-errors-stay-bounded
  (doseq [value [nil {} {:native {:acknowledgment (promise)}}]]
    (is (= [:control] (:path (turns/error #(session/await-control value 1))))))
  (fixtures/with-session [h conn cwd :codex {} false]
    (let [turn (session/start-turn! h {:prompt "finish"}) secret (apply str (repeat 10000 "private"))]
      (session/await-turn turn 2000)
      (doseq [raw [nil {:status secret} {:status :acknowledged :error {:kind :rpc :reason secret}}
                   {:status :failed :error {:kind :rpc :reason secret :message secret :rpc-code -32600}}]]
        (let [p (doto (promise) (deliver raw))
              control (with-redefs [codex/interrupt! (fn [& _] {:result p})] (session/interrupt! turn))]
          (if (= :failed (:status raw))
            (is (= {:kind :rpc :transport :codex-app-server :reason :interrupt :rpc-code -32600}
                   (:error (session/await-control control 1))))
            (let [e (turns/error #(session/await-control control 1))]
              (is (= :contract (:kind e)))
              (is (not (str/includes? (pr-str e) secret))))))))))
