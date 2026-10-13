(ns clajent.control-live-harness-test
  (:require [clojure.test :refer :all]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.control-live-support :as control]
            [clajent.process-test :as fixture]
            [clajent.claude-duplex-test :as peer]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.claude-turn :as turn]))

(def id "c5bcce9c-3562-4d6f-b665-447d9b410333")
(def settings {"managed" true "session" id
               "turn_cases" [{"mode" "controlled"} {"text" managed/marker}]})
(defn launch [cwd]
  (assoc (managed/claude-options cwd id) :binary peer/binary :include-partial-messages true))
(defn input-frames [cwd]
  (mapv json/read-str (str/split-lines (slurp (io/file cwd "seen.jsonl")))))

(deftest control-gate-no-launch
  (with-redefs [live/live-enabled? (constantly false)
                claude/open! (fn [_] (throw (AssertionError. "Must not launch")))]
    (doseq [f [control/run-smoke! #(control/exercise! (launch "/tmp") 1000)]]
      (is (= :live-tests-disabled (try (f) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))))))

(deftest native-shaped-interrupt-ack-terminal-and-reuse-are-separate
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (let [interrupt turn/interrupt! finisher (atom nil)]
        (with-redefs [turn/interrupt!
                      (fn [conn op]
                        ;; Root partial must be seen while the root result is still pending.
                        (is (seq (:text-preview (turn/snapshot op))))
                        (is (not (realized? (:result op))))
                        (let [c (interrupt conn op)]
                          (reset! finisher
                                  (future
                                    (is (= :acknowledged (:status (deref (:result c) 2000 nil))))
                                    (is (not (realized? (:result op))))
                                    (spit (io/file cwd "finish-turn") "")))
                          c))]
          (let [r (control/exercise! (launch cwd) 2000)]
            (when @finisher @@finisher)
            (is (= :completed (:status r)))
            (is (= :acknowledged (:control-status r)))
            (is (true? (:terminal-observed? r)))
            (is (= :failed (:terminal-status r)))
            (is (= "error_during_execution" (:terminal-subtype r)))
            (is (true? (:terminal-is-error? r)))
            (is (= :completed (:reuse-status r)))
            (is (true? (:reuse-marker-ok? r)))
            (is (true? (:reuse-session-matched? r)))
            (is (= 1 (:reuse-turn-index r)))
            (is (= ["user" "control_request" "user"] (mapv #(get % "type") (input-frames cwd))))
            (is (false? (:child-alive? r)))))))))

(deftest ack-without-root-terminal-does-not-attempt-reuse-or-retry
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (let [r (control/exercise! (launch cwd) 500) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :acknowledged (:control-status r)))
          (is (= :harness-timeout (get-in r [:error :kind])))
          (is (nil? (:reuse-status r)))
          (is (= ["user" "control_request"] (mapv #(get % "type") (input-frames cwd))))
          (is (false? (:child-alive? r)))
          (is (.exists file))
          (finally (.delete file)))))))

(deftest already-completed-turn-is-not-a-control-success
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc settings "turn_cases" [{"text" managed/marker}])]
      (let [start turn/start!]
        (with-redefs [turn/start! (fn [conn prompt]
                                   (let [op (start conn prompt)]
                                     (deref (:result op) 2000 nil)
                                     op))]
          (let [r (control/exercise! (launch cwd) 1000) file (io/file (:diagnostic-file r))]
            (try
              (is (= :failed (:status r)))
              (is (= :not-exercised (get-in r [:error :kind])))
              (is (nil? (:control-status r)))
              (is (= ["user"] (mapv #(get % "type") (input-frames cwd))))
              (is (false? (:child-alive? r)))
              (finally (.delete file)))))))))
