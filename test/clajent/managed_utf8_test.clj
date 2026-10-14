(ns clajent.managed-utf8-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clajent.session :as session]
            [clajent.internal.session :as managed]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.codex-connection :as codex]
            [clajent.process-test :as fixture]
            [clajent.session-test :as opening]
            [clajent.session-turn-test :as turns]
            [clajent.session-control-test :as controls]
            [clajent.turn-request-test :as fixtures]))

(defn- cause [provider]
  {:kind :transport :reason :invalid-utf8
   :transport (case provider :claude :claude-duplex :codex :codex-app-server)})
(defn- release! [cwd] (spit (io/file cwd "utf8-release") ""))
(defn- expected-partial [provider] (case provider :claude "Root partial" :codex "Part two"))
(defn- await-partial! [provider turn]
  (loop [n 0]
    (let [view (session/turn-snapshot turn)]
      (when-not (and (= :running (:phase view)) (= (expected-partial provider) (:text-preview view)))
        (when (> n 400) (throw (ex-info "Expected original partial did not arrive" {})))
        (Thread/sleep 5) (recur (inc n))))))
(defn- stopped! [provider conn cwd]
  (let [done (:done conn) result (deref done 4000 ::stuck)]
    (is (= :closed (:phase result)) result)
    (is (= (cause provider) (:close-error result)))
    (is (false? (:alive? result)))
    (is (integer? (:exit-code result)))
    (is (false? (fixture/fixture-alive? cwd)))
    (is (identical? done (:done conn)))
    (let [frozen (stdio/snapshot conn)]
      (is (nil? (stdio/close! conn {:kind :cancelled :reason :local-close})))
      (is (= frozen (stdio/snapshot conn))))
    (is (= (cause provider) (:close-error (stdio/snapshot conn))))
    result))

(deftest malformed-opening-retains-native-stage-and-original-cleanup
  ;; Claude has local process readiness, not a native handshake. Exercise both
  ;; deterministic orderings around the actual common opening-facts inspection.
  (doseq [[provider stage closed-before-facts?]
          [[:claude :launch true] [:claude :launch false]
           [:codex :initialize false] [:codex :thread-start false]]]
    (fixture/with-fixture [cwd (if (= stage :thread-start)
                                {"thread_cases" [{"mode" "utf8-opening"}]}
                                {"mode" "utf8-opening"})]
      (let [req (opening/opening provider cwd) captured (atom nil)
            native-open (case provider :claude claude/open! :codex codex/open!)
            capture (fn [opts]
                      (let [conn (native-open opts)]
                        (reset! captured conn)
                        (when (or closed-before-facts? (= :codex provider)) (release! cwd))
                        (when closed-before-facts?
                          (is (= :closed (:phase (deref (:done conn) 4000 ::stuck)))))
                        conn))
            _ (.setExecutable (io/file (:binary req)) true)
            result (with-redefs [claude/open! (if (= :claude provider) capture claude/open!)
                                codex/open! (if (= :codex provider) capture codex/open!)]
                     (session/open! req 5000))
            conn @captured done (:done conn)]
        (try
          (fixture/wait-file! cwd "utf8-waiting")
          (if (and (= :claude provider) (not closed-before-facts?))
            (do
              (is (= :opened (:status result)))
              (is (= :ready (get-in result [:opening-facts :connection :phase])))
              (is (= :unknown (get-in (session/snapshot (:handle result)) [:identity :observed :status])))
              (release! cwd)
              (stopped! provider conn cwd)
              (let [closed (session/close! (:handle result))]
                (is (= :closed (:status closed)))
                (is (= (cause provider) (get-in closed [:connection :close-error])))
                (is (= :unknown (get-in (session/snapshot (:handle result)) [:identity :observed :status])))
                (is (= closed (session/close! (:handle result))))))
            (do
              (is (= :failed (:status result)))
              (is (= stage (:stage result)))
              (is (not (contains? result :handle)))
              ;; The late Claude readiness check is a setup boundary; cleanup
              ;; separately retains the actual first encoding close cause.
              (is (= (if (= :claude provider) (assoc (cause provider) :reason :connection-closed)
                         (cause provider)) (:error result)))
              (is (= :closed (get-in result [:cleanup :status])))
              (is (= (cause provider) (get-in result [:cleanup :connection :close-error])))
              (stopped! provider conn cwd)))
          (is (identical? done (:done conn)))
          (is (= (case stage :initialize ["initialize"] :thread-start ["initialize" "initialized" "thread/start"] [])
                 (mapv #(get % "method") (turns/seen cwd))))
          (is (empty? (turns/inputs provider cwd)))
          (is (empty? (controls/controls provider cwd)))
          (is (= (= :thread-start stage) (.exists (io/file cwd "ready"))))
          (is (zero? (:pending-write-count (stdio/snapshot conn))))
          (when (= :codex provider) (is (zero? (get-in (codex/snapshot conn) [:rpc :pending-count]))))
          (finally (stdio/close! conn) (deref done 5000 nil)))))))

(deftest malformed-active-root-never-promotes-buffered-terminal
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "utf8-gated"}]} false]
      (let [prompt "λ\noriginal owned root" turn (session/start-turn! h {:prompt prompt})
            op (.-operation ^clajent.internal.session.OwnedTurn turn)
            signals (:native (session/turn-signals turn)) done (:done conn)]
        (fixture/wait-file! cwd "utf8-waiting")
        (await-partial! provider turn)
        (is (identical? (:written op) (:written signals)))
        (is (identical? (:result op) (:result signals)))
        (is (= :written (:status (deref (:written signals) 2000 ::stuck))))
        (is (= :pending (:status (session/await-turn turn 1))))
        (release! cwd)
        (let [native (deref (:result signals) 3000 ::stuck) report (session/await-turn turn 3000)]
          (is (= :closed (:status native)))
          (is (= :closed (:status report)))
          (is (= (cause provider) (:error native) (:error report)))
          (is (= (expected-partial provider) (:partial-text report)))
          (is (nil? (:answer report)))
          (is (nil? (get-in native [:native :terminal])))
          (is (= :known (get-in report [:identity :observed :status])))
          (is (= (:connection-id @(:state conn)) (get-in report [:identity :observed :connection-id])))
          (is (= (case provider :claude "synthetic-session" :codex "019b1e96-6935-7a02-a61e-325504b0b832")
                 (get-in report [:identity :observed :id])))
          (is (identical? native @(:result signals)))
          (is (= report (session/await-turn turn 1)))
          (is (= signals (:native (session/turn-signals turn))))
          (is (= [prompt] (mapv #(if (= :claude provider) (get-in % ["message" "content"])
                                    (get-in % ["params" "input" 0 "text"])) (turns/inputs provider cwd))))
          (is (empty? (controls/controls provider cwd)))
          (stopped! provider conn cwd)
          (is (identical? done (:done conn)))
          (let [closed (session/close! h)]
            (is (= :closed (:status closed)))
            (is (= (cause provider) (get-in closed [:connection :close-error])))
            (is (= closed (session/close! h)))))))))

(deftest malformed-control-closes-receipt-and-root-on-original-resources
  (doseq [provider [:claude :codex] acknowledged? [false true]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "controlled"}]
                                              "control_cases" [{"mode" (if acknowledged? "utf8-after-ack" "utf8-gated")}]} false]
      (let [turn (session/start-turn! h {:prompt "original controlled root"})
            root-signals (:native (session/turn-signals turn))]
        (await-partial! provider turn)
        (let [control (session/interrupt! turn)
              op (.-operation ^clajent.internal.session.OwnedControl control)
              signals (:native (session/control-signals control)) done (:done conn)]
          (fixture/wait-file! cwd "utf8-waiting")
          (doseq [[common native] [[:written :written] [:reply :reply] [:acknowledgment :result]]]
            (is (identical? (get op native) (get signals common))))
          (is (= :written (:status (deref (:written signals) 2000 ::stuck))))
          (let [before (session/await-control control (if acknowledged? 2000 1))]
            (is (= (if acknowledged? :acknowledged :pending) (:status before))))
          (is (= :pending (:status (session/await-turn turn 1))))
          (release! cwd)
          (let [reply (deref (:reply signals) 3000 ::stuck)
                ack (deref (:acknowledgment signals) 3000 ::stuck)
                receipt (session/await-control control 3000) root (session/await-turn turn 3000)]
            (is (= :closed (:status root)))
            (is (= (cause provider) (:error root)))
            (if acknowledged?
              (do (is (= :ok (:status reply)))
                  (is (= :acknowledged (:status ack) (:status receipt)))
                  (is (nil? (:error reply)))
                  (is (nil? (:error ack)))
                  (is (nil? (:error receipt))))
              (do (is (= :closed (:status reply) (:status ack) (:status receipt)))
                  (is (= (cause provider) (:error reply) (:error ack) (:error receipt)))))
            (is (nil? (:answer root)))
            (is (= (expected-partial provider) (:partial-text root)))
            (is (nil? (get-in @(:result root-signals) [:native :terminal])))
            (is (not (identical? (:acknowledgment signals) (:result root-signals))))
            (is (identical? reply @(:reply signals)))
            (is (identical? ack @(:acknowledgment signals)))
            (is (= root-signals (:native (session/turn-signals turn))))
            (is (= signals (:native (session/control-signals control))))
            (is (= receipt (session/await-control control 1)))
            (is (= root (session/await-turn turn 1)))
            (is (= 1 (count (turns/inputs provider cwd))))
            (is (= 1 (count (controls/controls provider cwd))))
            (stopped! provider conn cwd)
            (is (identical? done (:done conn)))
            (is (= (cause provider) (get-in (session/close! h) [:connection :close-error])))))))))
