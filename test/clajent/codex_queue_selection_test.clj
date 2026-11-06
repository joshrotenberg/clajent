(ns clajent.codex-queue-selection-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.edn :as edn]
            [clajent.live-support :as live]
            [clajent.codex-queue-live-support :as plan]
            [clajent.codex-queue-selection-support :as selection]
            [clajent.process-test :as fixture]
            [clajent.codex-connection-test :as peer]
            [clajent.internal.codex-connection :as connection]))
(def settings {"turn_cases" [{"mode" "controlled"}
                             {"text" "SELECT_SECOND" "auto_tail" {"text" "SELECT_FIRST"}}]
               "control_cases" [{"complete_after_ack" true}]})
(defn exercise! [cwd timeout]
  (selection/exercise! {:binary peer/binary :cwd cwd} (plan/thread-options cwd) "SELECT" timeout))
(defn cleanup! [r] (.delete (io/file (:diagnostic-file r))))
(deftest exact-gate
  (with-redefs [live/live-enabled? (constantly false)
                connection/open! (fn [_] (throw (AssertionError. "Must not launch")))]
    (doseq [f [selection/run-smoke! #(exercise! "/tmp" 1000)]]
      (is (= :live-tests-disabled (try (f) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))))))
(deftest non-head-request-and-tail-across-managed-handover
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [before-ack? [false true]]
      (fixture/with-fixture [cwd (assoc-in settings ["turn_cases" 1 "auto_tail" "before_ack"] before-ack?)]
        (let [r (exercise! cwd 2000) wire (peer/seen cwd)]
          (try
            (is (= :completed (:status r)))
            (is (true? (:selected-marker-ok? r)))
            (is (true? (:automatic-marker-ok? r)))
            (is (= "automatic-tail" (:automatic-turn-id r)))
            (is (true? (:observed-empty? r)))
            (is (= (second (:submission-ids r))
                   (get-in (first (filter #(= "thread/queue/start" (get % "method")) wire)) ["params" "queuedSubmissionId"])))
            (is (= 1 (count (filter #(= "turn/start" (get % "method")) wire))))
            (is (= 1 (count (filter #(= "thread/queue/start" (get % "method")) wire))))
            (is (not-any? #(= "turn/steer" (get % "method")) wire))
            (when before-ack? (is (= :managed-side (:automatic-start-source r))))
            (is (some #(= "automatic-tail" (get-in % [:params "turn" "id"])) (:trace (edn/read-string (slurp (:diagnostic-file r))))))
            (is (false? (:child-alive? r)))
            (finally (cleanup! r))))))))
(deftest wrong-selected-or-automatic-answer-and-extra-turn-stay-failures
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [[config reason] [[(assoc-in settings ["turn_cases" 1 "text"] "SELECT_FIRST") :selected-answer]
                             [(assoc-in settings ["turn_cases" 1 "auto_tail" "text"] "wrong") :automatic-answer]
                             [(assoc-in settings ["turn_cases" 1 "auto_tail" "status"] "interrupted") :automatic-answer]
                             [(assoc-in settings ["turn_cases" 1 "auto_tail" "extra_turn"] true) :extra-turn]
                             [(assoc-in settings ["turn_cases" 1 "auto_tail" "leave_queue"] true) :queue-after]]]
      (fixture/with-fixture [cwd config]
        (let [r (exercise! cwd 2000) wire (peer/seen cwd)]
          (try
            (is (= :failed (:status r)))
            (is (= reason (get-in r [:error :reason])))
            (is (= 1 (count (filter #(= "thread/queue/start" (get % "method")) wire))))
            (is (not-any? #(= "turn/steer" (get % "method")) wire))
            (is (false? (:child-alive? r)))
            (finally (cleanup! r))))))))
(deftest missing-or-foreign-start-never-establishes-remaining-completion
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [option ["omit_start" "wrong_thread"]]
      (fixture/with-fixture [cwd (assoc-in settings ["turn_cases" 1 "auto_tail" option] true)]
        (let [r (exercise! cwd 300)]
          (try
            (is (= :failed (:status r)))
            (is (= :harness-timeout (get-in r [:error :kind])))
            (is (true? (:selected-marker-ok? r)))
            (is (nil? (:automatic-marker-ok? r)))
            (is (false? (:child-alive? r)))
            (finally (cleanup! r))))))))
