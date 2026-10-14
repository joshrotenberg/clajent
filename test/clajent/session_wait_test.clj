(ns clajent.session-wait-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clajent.session :as session]
            [clajent.session-structured-result-test :as structured]
            [clajent.session-result-test :as guards]
            [clajent.session-control-test :as controls]
            [clajent.turn-request-test :as fixtures]
            [clajent.session-turn-test :as turns]
            [clajent.process-test :as process-fixture]))

(defn interrupted-wait [wait!]
  ;; Interrupt only the caller thread, never the owned native child/operation.
  (let [entered (promise) outcome (promise)
        caller (Thread.
                ^Runnable
                (fn []
                  (deliver entered true)
                  (try
                    (deliver outcome {:unexpected-return (wait!)})
                    (catch InterruptedException error
                      (deliver outcome {:exception error
                                        :interrupt-preserved? (.isInterrupted (Thread/currentThread))}))
                    (catch Throwable error
                      (deliver outcome {:unexpected-error error})))))]
    (.setDaemon caller true)
    (.start caller)
    (try
      (is (= true (deref entered 2000 ::stuck)))
      (.interrupt caller)
      (let [result (deref outcome 3000 ::stuck)]
        (.join caller 1000)
        (is (not (.isAlive caller)))
        (is (instance? InterruptedException (:exception result)))
        (is (true? (:interrupt-preserved? result)))
        result)
      (finally (.interrupt caller) (.join caller 1000)))))

(deftest interrupted-text-and-structured-waits-leave-the-original-root-pending
  (doseq [provider [:claude :codex]]
    (structured/with-session [h conn cwd provider
                              {"managed" true "turn_cases" [{"mode" "gated" "text" "false"
                                                              "structured_output" false}]} true]
      (let [turn (session/start-turn! h (structured/request provider true))
            signals (:native (session/turn-signals turn)) result (:result signals)]
        (process-fixture/wait-file! cwd "turn-ready")
        (deref (or (:session-context signals) (:observed-turn signals)) 2000 ::stuck)
        (guards/no-new-effects
          (interrupted-wait #(session/await-turn turn 10000))
          (interrupted-wait #(session/await-structured-turn turn (structured/format-for provider) 10000)))
        (is (not (realized? result)))
        (is (identical? result (get-in (session/turn-signals turn) [:native :result])))
        (is (= 1 (count (turns/inputs provider cwd))))
        (is (empty? (controls/controls provider cwd)))
        (is (:alive? (:connection (session/snapshot h))))
        (spit (io/file cwd "turn-release") "")
        (let [text (session/await-turn turn 2000)
              report (session/await-structured-turn turn (structured/format-for provider) 2000)]
          (is (= :completed (:status text) (get-in report [:root :status])))
          (is (= "false" (:answer text)))
          (is (= {:status :decoded :data false} (:output report)))
          (is (= (:identity text) (get-in report [:root :identity])))
          (is (= 1 (count (turns/inputs provider cwd)))))
        (is (= :closed (:status (session/close! h))))
        (is (false? (:alive? (:connection (session/snapshot h)))))))))

(deftest interrupted-receipt-waits-do-not-resend-or-change-root-settlement
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider
                           {"managed" true "turn_cases" [{"mode" "controlled"} {}]
                            "control_cases" [{"mode" "terminal-first"}]} false]
      (let [[turn _] (controls/start-active! provider h cwd)
            control (session/interrupt! turn)
            receipt (get-in (session/control-signals control) [:native :acknowledgment])
            root (session/await-turn turn 2000)]
        (is (contains? #{:failed :interrupted} (:status root)))
        (is (not (realized? receipt)))
        (guards/no-new-effects (interrupted-wait #(session/await-control control 10000)))
        (is (not (realized? receipt)))
        (is (identical? receipt (get-in (session/control-signals control) [:native :acknowledgment])))
        (is (= root (session/await-turn turn 1)))
        (is (= 1 (count (controls/controls provider cwd))))
        (controls/release-ack! provider conn cwd)
        (let [ack (session/await-control control 2000)]
          (is (= :acknowledged (:status ack)))
          (is (= (:identity root) (:identity ack))))
        (is (= :completed (:status (session/await-turn (session/start-turn! h {:prompt "explicit reuse"}) 2000))))
        (is (= 2 (count (turns/inputs provider cwd))))
        (is (= 1 (count (controls/controls provider cwd))))
        (is (= :closed (:status (session/close! h))))
        (is (false? (:alive? (:connection (session/snapshot h)))))))))
