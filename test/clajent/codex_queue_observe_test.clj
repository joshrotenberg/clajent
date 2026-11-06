(ns clajent.codex-queue-observe-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.edn :as edn]
            [clajent.live-support :as live]
            [clajent.codex-queue-live-support :as plan]
            [clajent.codex-queue-observe-support :as observe]
            [clajent.process-test :as fixture]
            [clajent.codex-connection-test :as peer]
            [clajent.internal.codex-connection :as connection]))
(def marker "AUTO_QUEUE_λ")
(defn exercise! [cwd timeout]
  (observe/exercise! {:binary peer/binary :cwd cwd} (plan/thread-options cwd) marker "caller-auto" timeout))
(deftest no-launch-gate
  (with-redefs [live/live-enabled? (constantly false)
                connection/open! (fn [_] (throw (AssertionError. "Must not launch")))]
    (doseq [f [observe/run-smoke! #(exercise! "/tmp" 1000)]]
      (is (= :live-tests-disabled (try (f) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))))))
(deftest automatic-start-marker-terminal-and-empty-page-without-explicit-start
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd {"queue_cases" [{"mode" "auto-complete" "text" marker}]}]
      (let [r (exercise! cwd 2000) file (io/file (:trace-file r))]
        (try
          (is (= :completed (:status r)))
          (is (= :queued (:receipt-status r)))
          (is (true? (:automatic-start-observed? r)))
          (is (= "automatic-1" (:turn-id r)))
          (is (true? (:marker-ok? r)))
          (is (true? (:observed-empty? r)))
          (is (false? (:explicit-start-sent? r)))
          (is (not-any? #{"turn/start" "thread/queue/start" "turn/steer"} (map #(get % "method") (peer/seen cwd))))
          (is (some #(= "turn/started" (:method %)) (:trace (edn/read-string (slurp file)))))
          (is (false? (:child-alive? r)))
          (finally (.delete file)))))))
(deftest wrong-marker-and-terminal-without-start-remain-failures
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [[case reason] [[{"mode" "auto-complete" "text" "wrong"} :observed-answer]
                           [{"mode" "auto-missing-start" "text" marker} :terminal-before-start]]]
      (fixture/with-fixture [cwd {"queue_cases" [case]}]
        (let [r (exercise! cwd 2000) file (io/file (:trace-file r))]
          (try
            (is (= :failed (:status r)))
            (is (= reason (get-in r [:error :reason])))
            (is (false? (:explicit-start-sent? r)))
            (is (false? (:child-alive? r)))
            (finally (.delete file))))))))
(deftest foreign-thread-or-receipt-only-do-not-establish-delivery
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [case [{"mode" "auto-wrong-thread" "text" marker} {}]]
      (fixture/with-fixture [cwd {"queue_cases" [case]}]
        (let [r (exercise! cwd 200) file (io/file (:trace-file r))]
          (try
            (is (= :failed (:status r)))
            (is (= :harness-timeout (get-in r [:error :kind])))
            (is (nil? (:automatic-start-observed? r)))
            (is (false? (:child-alive? r)))
            (finally (.delete file))))))))
