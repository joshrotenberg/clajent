(ns clajent.session-wait-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clajent.session :as session]
            [clajent.session-test :as opening]
            [clajent.internal.process :as process]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.codex-connection :as codex]
            [clajent.internal.codex-thread :as native-thread]
            [clajent.codex-connection-test :as codex-peer]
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


(deftest interrupted-close-wait-preserves-failed-report-and-owned-cleanup
  (doseq [provider [:claude :codex] pre-interrupted? [false true]]
    (process-fixture/with-fixture [cwd {"hold_after_stdin" true}]
      (let [req (opening/opening provider cwd)
            captured (atom nil) opens (atom 0) cleanups (atom 0)
            cleanup-entered (promise) release (promise) outcome (promise)
            caller-ref (atom nil)
            terminate process/terminate! claude-open claude/open! codex-open codex/open!
            capture (fn [open opts]
                      (swap! opens inc)
                      (let [conn (open opts)] (reset! captured conn) conn))]
        (.setExecutable (io/file (:binary req)) true)
        (with-redefs [claude/open! #(capture claude-open %)
                      codex/open! #(capture codex-open %)
                      process/terminate!
                      (fn [& args]
                        (swap! cleanups inc)
                        (deliver cleanup-entered {:worker-flag (.isInterrupted (Thread/currentThread))})
                        (deref release 5000 nil)
                        (apply terminate args))]
          (let [opened (session/open! req 10000) h (:handle opened)
                done (:done @captured)
                caller (Thread. ^Runnable
                                (fn []
                                  (when pre-interrupted? (.interrupt (Thread/currentThread)))
                                  (try
                                    (let [report (session/close! h)]
                                      (deliver outcome {:report report
                                                        :flag (.isInterrupted (Thread/currentThread))}))
                                    (catch Throwable error (deliver outcome {:unexpected-error error})))))]
            (.setDaemon caller true)
            (reset! caller-ref caller)
            (try
              (is (= :opened (:status opened)))
              (process-fixture/wait-ready! cwd)
              (.start caller)
              (is (= {:worker-flag false} (deref cleanup-entered 2000 ::pending)))
              (when-not pre-interrupted? (.interrupt caller))
              (let [result (deref outcome 2000 ::pending)
                    s (session/snapshot h)]
                (.join caller 1000)
                (is (not (.isAlive caller)))
                (is (= {:status :failed :error {:kind :transport :reason :cleanup}} (:report result)))
                (is (true? (:flag result)))
                (is (identical? done (:done @captured)))
                (is (not (realized? done)))
                (is (true? (get-in s [:connection :closed?])))
                (is (= :closing (get-in s [:connection :phase])))
                (is (= :local-close (get-in s [:connection :close-error :reason])))
                (is (process-fixture/fixture-alive? cwd))
                (is (= 1 @opens @cleanups)))
              (deliver release true)
              (let [finished (deref done 5000 ::pending)
                    closed (session/close! h)]
                (is (= :closed (:phase finished)))
                (is (false? (:alive? finished)))
                (is (= :closed (:status closed)))
                (is (= closed (session/close! h)))
                (is (identical? done (:done @captured)))
                (is (= 1 @opens @cleanups))
                (is (false? (process-fixture/fixture-alive? cwd)))
                (if (= :codex provider)
                  (is (= ["initialize" "initialized" "thread/start"]
                         (mapv #(get % "method") (codex-peer/seen cwd))))
                  (is (not (.exists (io/file cwd "seen.jsonl"))))))
              (finally
                (deliver release true)
                (when-let [thread @caller-ref]
                  (.interrupt ^Thread thread)
                  (.join ^Thread thread 1000))
                (when @captured
                  (stdio/close! @captured)
                  (deref done 5000 nil)
                  (when (.isAlive ^Process (:child @captured))
                    (terminate (:child @captured))))))))))))

(deftest interrupted-failed-opening-cleanup-preserves-setup-error-and-flag
  (process-fixture/with-fixture [cwd {"mode" "init-error" "hold_after_stdin" true}]
    (let [req (opening/opening :codex cwd)
          captured (atom nil) opens (atom 0) cleanups (atom 0)
          cleanup-entered (promise) release (promise) outcome (promise)
          terminate process/terminate! native-open codex/open!
          caller (Thread. ^Runnable
                          (fn []
                            (try
                              (let [report (session/open! req 10000)]
                                (deliver outcome {:report report :flag (.isInterrupted (Thread/currentThread))}))
                              (catch Throwable error (deliver outcome {:unexpected-error error})))))]
      (.setExecutable (io/file (:binary req)) true)
      (.setDaemon caller true)
      (with-redefs [codex/open! (fn [opts]
                                 (swap! opens inc)
                                 (let [conn (native-open opts)] (reset! captured conn) conn))
                    process/terminate! (fn [& args]
                                         (swap! cleanups inc)
                                         (deliver cleanup-entered true)
                                         (deref release 5000 nil)
                                         (apply terminate args))]
        (try
          (.start caller)
          (is (true? (deref cleanup-entered 2000 false)))
          (.interrupt caller)
          (let [result (deref outcome 2000 ::pending) report (:report result)
                done (:done @captured)]
            (.join caller 1000)
            (is (not (.isAlive caller)))
            (is (true? (:flag result)))
            (is (= :failed (:status report)))
            (is (= :initialize (:stage report)))
            (is (= :rpc (get-in report [:error :kind])))
            (is (= :initialize-error (get-in report [:error :reason])))
            (is (integer? (get-in report [:error :rpc-code])))
            (is (= {:status :failed :error {:kind :transport :reason :cleanup}} (:cleanup report)))
            (is (not (contains? report :handle)))
            (is (not (realized? done)))
            (is (process-fixture/fixture-alive? cwd))
            (is (= 1 @opens @cleanups))
            (is (= ["initialize"] (mapv #(get % "method") (codex-peer/seen cwd))))
            (deliver release true)
            (let [finished (deref done 5000 ::pending)]
              (is (= :closed (:phase finished)))
              (is (false? (:alive? finished)))
              (is (identical? done (:done @captured)))
              (is (false? (process-fixture/fixture-alive? cwd)))
              (is (= 1 @opens @cleanups))))
          (finally
            (deliver release true)
            (.interrupt caller)
            (.join caller 1000)
            (when @captured
              (stdio/close! @captured)
              (deref (:done @captured) 5000 nil)
              (when (.isAlive ^Process (:child @captured))
                (terminate (:child @captured))))))))))


(deftest interrupted-opening-stage-keeps-failed-report-cleanup-and-caller-flag
  (doseq [[stage method marker settings methods restore-native?]
          [[:initialize "initialize" "initialize-waiting" {"mode" "hang-init"} ["initialize"] false]
           [:thread-start "thread/start" "thread-waiting" {"thread_cases" [{"mode" "hang"}]}
            ["initialize" "initialized" "thread/start"] false]
           [:initialize "initialize" "initialize-waiting" {"mode" "hang-init"} ["initialize"] true]]
          pre-wait? [false true]]
    (process-fixture/with-fixture [cwd settings]
      (let [req (-> (opening/opening :codex cwd)
                    (assoc-in [:initialization :timeout-ms] 10000)
                    (assoc :thread-timeout-ms 10000))
            captured (atom nil) opens (atom 0) cleanups (atom 0) requests (atom [])
            target (promise) outcome (promise) projected (atom nil) cleanup-flags (atom [])
            native-open codex/open! request! codex/request! start-thread native-thread/start!
            initialize! codex/initialize! timed-deref deref terminate process/terminate!
            caller (Thread. ^Runnable
                            (fn []
                              (try
                                (let [report (session/open! req 5000)]
                                  (deliver outcome {:report report :flag (.isInterrupted (Thread/currentThread))}))
                                (catch Throwable error (deliver outcome {:unexpected-error error})))))]
        (.setExecutable (io/file (:binary req)) true)
        (.setDaemon caller true)
        (with-redefs [clojure.core/deref
                      (fn
                        ([value] (timed-deref value))
                        ([value timeout default]
                         (when (and (identical? caller (Thread/currentThread))
                                    (identical? value (:done @captured)))
                           (swap! cleanup-flags conj (.isInterrupted (Thread/currentThread))))
                         (timed-deref value timeout default)))
                      codex/initialize! (fn [& args]
                                          (try (apply initialize! args)
                                               (catch InterruptedException error
                                                 ;; Simulate a native collaborator restoring before rethrow.
                                                 (when restore-native? (.interrupt (Thread/currentThread)))
                                                 (throw error))))
                      codex/open! (fn [opts]
                                   (swap! opens inc)
                                   (let [conn (native-open opts)] (reset! captured conn) conn))
                      codex/request! (fn [conn name params & args]
                                       (let [operation (apply request! conn name params args)]
                                         ;; The native3-arity delegates through the4-arity var.
                                         ;; Count/inject once at that actual request boundary.
                                         (when (seq args)
                                           (swap! requests conj name)
                                           (when (= method name)
                                             ;; Marker follows a fully recorded native fixture request.
                                             (process-fixture/wait-file! cwd marker)
                                             (deliver target operation)
                                             (when pre-wait? (.interrupt (Thread/currentThread)))))
                                         operation))
                      native-thread/start! (fn [conn opts]
                                             (let [operation (start-thread conn opts)]
                                               (reset! projected operation) operation))
                      process/terminate! (fn [& args] (swap! cleanups inc) (apply terminate args))]
          (try
            (.start caller)
            (let [operation (deref target 3000 ::pending)]
              (is (map? operation))
              (is (= :written (:status (deref (:written operation) 1000 ::pending))))
              (when-not pre-wait? (.interrupt caller))
              (let [result (deref outcome 6000 ::pending) report (:report result)
                    conn @captured finished (deref (:done conn) 1000 ::pending)]
                (.join caller 1000)
                (is (not (.isAlive caller)))
                (is (true? (:flag result)))
                (is (= [false] @cleanup-flags) "restored intent must not short-circuit cleanup waiting")
                (is (= :failed (:status report)))
                (is (= stage (:stage report)))
                (is (= {:kind :transport :transport :codex-app-server :reason :setup} (:error report)))
                (is (= :closed (get-in report [:cleanup :status])))
                (is (false? (get-in report [:cleanup :connection :alive?])))
                (is (not (contains? report :handle)))
                (is (not (contains? report :opening-facts)))
                (is (= :closed (:phase finished)))
                (is (false? (:alive? finished)))
                (is (false? (process-fixture/fixture-alive? cwd)))
                (is (= 1 @opens @cleanups))
                (is (= (if (= stage :initialize) ["initialize"] ["initialize" "thread/start"]) @requests))
                (is (= methods (mapv #(get % "method") (codex-peer/seen cwd))))
                (is (= :closed (:status (deref (:reply operation) 1000 ::pending))))
                (is (zero? (get-in (codex/snapshot conn) [:rpc :pending-count])))
                (when (= stage :thread-start)
                  (is (identical? (:reply operation) (:reply @projected)))
                  (is (= :closed (:status (deref (:result @projected) 1000 ::pending)))))))
            (finally
              (.interrupt caller)
              (.join caller 1000)
              (when @captured
                (stdio/close! @captured)
                (deref (:done @captured) 5000 nil)
                (when (.isAlive ^Process (:child @captured))
                  (terminate (:child @captured)))))))))))
