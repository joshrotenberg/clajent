(ns clajent.codex-interrupt-live-harness-test
  (:require [clojure.test :refer :all]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-interrupt-live-support :as interrupt]
            [clajent.codex-steer-live-harness-test :as steer-fixture]
            [clajent.process-test :as fixture]
            [clajent.codex-connection-test :as peer]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as turn]))

(def settings {"turn_cases" [{"mode" "controlled"} {"text" managed/marker}]
               "control_cases" [{"complete_after_ack" true}]})
(defn exercise! [cwd timeout]
  (interrupt/exercise! {:binary peer/binary :cwd cwd} (managed/thread-options cwd) timeout))

(deftest exact-gate-never-launches
  (with-redefs [live/live-enabled? (constantly false)
                connection/open! (fn [_] (throw (AssertionError. "Must not launch")))]
    (doseq [f [interrupt/run-smoke! #(exercise! "/tmp" 1000)]]
      (is (= :live-tests-disabled (try (f) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))))))

(deftest native-shaped-interrupted-terminal-and-new-turn-reuse
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (let [send turn/interrupt!]
        (with-redefs [turn/interrupt! (fn [conn op]
                                      (is (seq (:text-preview (turn/snapshot op))))
                                      (is (not (realized? (:result op))))
                                      (send conn op))]
          (let [r (exercise! cwd 2000)
                wire (get (first (filter #(= "turn/interrupt" (get % "method")) (peer/seen cwd))) "params")]
            (is (= :completed (:status r)))
            (is (= :acknowledged (:control-status r)))
            (is (true? (:control-target-matched? r)))
            (is (= :interrupted (:terminal-status r)))
            (is (= "interrupted" (:terminal-native-status r)))
            (is (true? (:terminal-scoped? r)))
            (is (true? (:reuse-marker-ok? r)))
            (is (true? (:reuse-thread-matched? r)))
            (is (true? (:reuse-distinct-turn? r)))
            (is (= {"threadId" (:thread-id r) "turnId" (:turn-id r)} wire))
            (is (= ["turn/start" "turn/interrupt" "turn/start"] (steer-fixture/control-methods cwd)))
            (is (= :closed (:closed-phase r)))
            (is (false? (:child-alive? r)))))))))

(deftest acknowledgment-and-completed-or-failed-terminal-do-not-prove-interruption
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [native-status ["completed" "failed"]]
      (fixture/with-fixture [cwd (assoc-in settings ["control_cases" 0 "terminal_status"] native-status)]
        (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
          (try
            (is (= :failed (:status r)))
            (is (= :acknowledged (:control-status r)))
            (is (= native-status (:terminal-native-status r)))
            (is (= :interrupt-terminal (get-in r [:error :reason])))
            (is (nil? (:reuse-status r)))
            (is (= ["turn/start" "turn/interrupt"] (steer-fixture/control-methods cwd)))
            (is (false? (:child-alive? r)))
            (finally (.delete file))))))))

(deftest ack-only-timeout-never-reuses-or-retries
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc settings "control_cases" [{}])]
      (let [r (exercise! cwd 500) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :acknowledged (:control-status r)))
          (is (= :harness-timeout (get-in r [:error :kind])))
          (is (nil? (:reuse-status r)))
          (is (= ["turn/start" "turn/interrupt"] (steer-fixture/control-methods cwd)))
          (is (false? (:child-alive? r)))
          (is (.exists file))
          (finally (.delete file)))))))

(deftest rpc-rejection-retains-failure-without-host-fallback-or-reuse
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc settings "control_cases" [{"mode" "rpc-error"}])]
      (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :failed (:control-status r)))
          (is (= :rpc (get-in r [:error :kind])))
          (is (nil? (:terminal-status r)))
          (is (= ["turn/start" "turn/interrupt"] (steer-fixture/control-methods cwd)))
          (is (false? (:child-alive? r)))
          (finally (.delete file)))))))

(deftest already-completed-is-not-exercised-with-original-result-in-local-diagnostics
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd {"turn_cases" [{"text" "already done"}]}]
      (let [start turn/start!]
        (with-redefs [turn/start! (fn [conn ref prompt]
                                   (let [op (start conn ref prompt)] (deref (:result op) 2000 nil) op))]
          (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
            (try
              (is (= :failed (:status r)))
              (is (= :not-exercised (get-in r [:error :kind])))
              (is (nil? (:control-status r)))
              (is (= ["turn/start"] (steer-fixture/control-methods cwd)))
              (is (some #(= :completed (get-in % [:settled-result :status]))
                        (:trace (edn/read-string (slurp file)))))
              (is (false? (:child-alive? r)))
              (finally (.delete file)))))))))

(deftest interrupted-terminal-with-wrong-reuse-answer-remains-failed
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc-in settings ["turn_cases" 1 "text"] "wrong")]
      (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :interrupted (:terminal-status r)))
          (is (= :completed (:reuse-status r)))
          (is (false? (:reuse-marker-ok? r)))
          (is (= ["turn/start" "turn/interrupt" "turn/start"] (steer-fixture/control-methods cwd)))
          (is (false? (:child-alive? r)))
          (finally (.delete file)))))))
