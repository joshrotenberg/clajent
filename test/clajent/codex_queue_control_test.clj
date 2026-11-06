(ns clajent.codex-queue-control-test
  (:require [clajent.internal.codex-turn]
            [clojure.test :refer [deftest is]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clajent.live-support :as live]
            [clajent.codex-queue-live-support :as queued]
            [clajent.codex-queue-control-support :as control]
            [clajent.process-test :as fixture]
            [clajent.codex-connection-test :as peer]
            [clajent.internal.codex-connection :as connection]))
(def marker "QUEUE_CONTROL_FIXTURE")
(def settings {"turn_cases" [{"mode" "controlled"} {"text" marker}]
               "control_cases" [{"complete_after_ack" true}]})
(defn exercise! [cwd timeout]
  (control/exercise! {:binary peer/binary :cwd cwd} (queued/thread-options cwd) marker "client-control" timeout))
(defn wire-methods [cwd] (mapv #(get % "method") (peer/seen cwd)))
(defn cleanup! [r] (.delete (io/file (:diagnostic-file r))))
(deftest exact-gate
  (with-redefs [live/live-enabled? (constantly false)
                connection/open! (fn [_] (throw (AssertionError. "Must not launch")))]
    (doseq [f [control/run-smoke! #(exercise! "/tmp" 500)]]
      (is (= :live-tests-disabled (try (f) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))))))
(deftest active-queue-survives-interruption-and-selected-start-completes
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (let [r (exercise! cwd 2000) wire (peer/seen cwd)]
        (try
          (is (= :completed (:status r)))
          (doseq [key [:partial-observed? :listed-while-active? :remained-after-interrupt? :marker-ok? :observed-empty?]]
            (is (true? (get r key)) key))
          (is (= :interrupted (:interrupt-terminal-status r)))
          (is (not= (:first-turn-id r) (:queued-turn-id r)))
          (is (= ["initialize" "initialized" "thread/start" "turn/start" "thread/queue/add"
                  "thread/queue/list" "turn/interrupt" "thread/queue/list" "thread/queue/start" "thread/queue/list"] (wire-methods cwd)))
          (is (= (:submission-id r) (get-in (first (filter #(= "thread/queue/start" (get % "method")) wire)) ["params" "queuedSubmissionId"])))
          (is (some #(= (:first-turn-id r) (get-in % [:native :terminal "id"]))
                    (:trace (edn/read-string (slurp (:diagnostic-file r))))))
          (is (false? (:child-alive? r)))
          (finally (cleanup! r)))))))
(deftest failure-stages-do-not-start-replacements-or-retry
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [[config stage reason] [[(assoc settings "queue_cases" [{"mode" "rpc-error"}]) :queue-add nil]
                                 [(assoc settings "queue_list_cases" [{"reply" {"data" [] "nextCursor" nil}}]) :queue-list-active :pending-input]
                                 [(assoc-in settings ["control_cases" 0 "terminal_status"] "completed") :interrupted-terminal :interrupt-terminal]
                                 [(assoc settings "control_cases" [{}]) :interrupted-terminal nil]
                                 [(assoc settings "queue_list_cases" [{} {"reply" {"data" [] "nextCursor" nil}}]) :queue-list-interrupted :pending-input]
                                 [(assoc-in settings ["turn_cases" 1 "text"] "wrong") :queued-terminal :queued-answer]]]
      (fixture/with-fixture [cwd config]
        (let [r (exercise! cwd 500) seen (wire-methods cwd)]
          (try
            (is (= :failed (:status r)))
            (is (= stage (:stage r)))
            (when reason (is (= reason (get-in r [:error :reason]))))
            (is (= 1 (count (filter #{"turn/start"} seen))))
            (is (<= (count (filter #{"turn/interrupt"} seen)) 1))
            (is (= (if (= stage :queued-terminal) 1 0) (count (filter #{"thread/queue/start"} seen))))
            (is (not-any? #{"turn/steer"} seen))
            (is (false? (:child-alive? r)))
            (finally (cleanup! r))))))))

(deftest early-completion-is-not-a-mid-turn-success
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd {"turn_cases" [{"text" "already done"}]}]
      (let [start clajent.internal.codex-turn/start!]
        (with-redefs [clajent.internal.codex-turn/start!
                      (fn [conn ref prompt]
                        (let [op (start conn ref prompt)] (deref (:result op) 2000 nil) op))]
          (let [r (exercise! cwd 2000)]
            (try
              (is (= :failed (:status r)))
              (is (= :not-exercised (get-in r [:error :kind])))
              (is (= :active-partial (:stage r)))
              (is (not-any? #{"thread/queue/add" "turn/interrupt" "thread/queue/start"} (wire-methods cwd)))
              (is (false? (:child-alive? r)))
              (finally (cleanup! r)))))))))
