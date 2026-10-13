(ns clajent.codex-queue-live-harness-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-queue-live-support :as queue]
            [clajent.process-test :as fixture]
            [clajent.codex-connection-test :as peer]
            [clajent.internal.codex-connection :as connection]))

(def marker "CLAJENT_QUEUE_synthetic-λ")
(def message-id "caller-λ")
(def settings {"turn_cases" [{"text" marker}]})
(defn exercise! [cwd timeout]
  (queue/exercise! {:binary peer/binary :cwd cwd} (queue/thread-options cwd) marker message-id timeout))
(defn queue-methods [cwd]
  (filterv #{"thread/queue/add" "thread/queue/list" "thread/queue/start" "turn/start" "turn/steer"}
           (mapv #(get % "method") (peer/seen cwd))))

(deftest gate-and-experimental-opt-in
  (with-redefs [live/live-enabled? (constantly false)
                connection/open! (fn [_] (throw (AssertionError. "Must not launch")))]
    (doseq [f [queue/run-smoke! #(exercise! "/tmp" 1000)]]
      (is (= :live-tests-disabled (try (f) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e))))))))
  (is (true? (get-in queue/client ["capabilities" "experimentalApi"])))
  (is (false? (:ephemeral (queue/thread-options "/tmp")))))

(deftest receipt-list-exact-selected-start-final-and-removal
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (let [r (exercise! cwd 2000) frames (peer/seen cwd)
            start (first (filter #(= "thread/queue/start" (get % "method")) frames))
            add (first (filter #(= "thread/queue/add" (get % "method")) frames))]
        (is (= :completed (:status r)))
        (is (false? (get-in (first (filter #(= "thread/start" (get % "method")) frames)) ["params" "ephemeral"])))
        (is (true? (:experimental-opt-in? r)))
        (is (= :queued (:receipt-status r)))
        (is (true? (:listed-input-matched? r)))
        (is (= {"threadId" (:thread-id r) "queuedSubmissionId" (:submission-id r)} (get start "params")))
        (is (= message-id (get-in add ["params" "clientUserMessageId"])))
        (is (= (queue/prompt marker) (get-in add ["params" "input" 0 "text"])))
        (is (= :started (:started-status r)))
        (is (= :completed (:terminal-status r)))
        (is (true? (:terminal-scoped? r)))
        (is (true? (:marker-ok? r)))
        (is (true? (:observed-empty? r)))
        (is (= ["thread/queue/add" "thread/queue/list" "thread/queue/start" "thread/queue/list"] (queue-methods cwd)))
        (is (false? (:child-alive? r)))))))

(deftest rpc-add-rejection-never-starts-or-falls-back
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd {"queue_cases" [{"mode" "rpc-error"}]}]
      (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :queue-add (:stage r)))
          (is (= :rpc (get-in r [:error :kind])))
          (is (false? (:client-message-matched? r)))
          (is (false? (:queued-start-attempted? r)))
          (is (= ["thread/queue/add"] (queue-methods cwd)))
          (is (false? (:child-alive? r)))
          (is (.exists file))
          (finally (.delete file)))))))

(deftest missing-or-altered-listing-does-not-start-submission
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [config [{"queue_list_cases" [{"reply" {"data" [] "nextCursor" nil}}]}
                    {"queue_cases" [{"submission" {"input" [{"type" "text" "text" "changed"}]}}]}]]
      (fixture/with-fixture [cwd config]
        (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
          (try
            (is (= :failed (:status r)))
            (is (= :queue-list-before (:stage r)))
            (is (= :queue-before (get-in r [:error :reason])))
            (is (false? (:queued-start-attempted? r)))
            (is (= ["thread/queue/add" "thread/queue/list"] (queue-methods cwd)))
            (is (some #(= "thread/queue/changed" (:method %))
                      (:trace (clojure.edn/read-string (slurp file)))))
            (is (false? (:child-alive? r)))
            (finally (.delete file))))))))

(deftest start-and-receipts-without-completion-time-out
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd {"turn_cases" [{"mode" "gated"}]}]
      (let [r (exercise! cwd 300) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :queued-turn (:stage r)))
          (is (= :started (:started-status r)))
          (is (= :harness-timeout (get-in r [:error :kind])))
          (is (nil? (:terminal-status r)))
          (is (= ["thread/queue/add" "thread/queue/list" "thread/queue/start"] (queue-methods cwd)))
          (is (false? (:child-alive? r)))
          (finally (.delete file)))))))

(deftest completed-with-wrong-marker-remains-a-failure
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd {"turn_cases" [{"text" "wrong"}]}]
      (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :completed (:terminal-status r)))
          (is (false? (:marker-ok? r)))
          (is (= :queued-answer (get-in r [:error :reason])))
          (is (= ["thread/queue/add" "thread/queue/list" "thread/queue/start"] (queue-methods cwd)))
          (is (false? (:child-alive? r)))
          (finally (.delete file)))))))

(deftest completed-answer-with-remaining-entry-fails-removal-check
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc settings "queue_list_cases"
                                    [{} {"reply" {"data" [{"id" "queue-1" "clientUserMessageId" message-id
                                                           "input" []}] "nextCursor" nil}}])]
      (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :queue-list-after (:stage r)))
          (is (true? (:marker-ok? r)))
          (is (false? (:observed-empty? r)))
          (is (= :queue-after (get-in r [:error :reason])))
          (is (= ["thread/queue/add" "thread/queue/list" "thread/queue/start" "thread/queue/list"] (queue-methods cwd)))
          (is (false? (:child-alive? r)))
          (finally (.delete file)))))))
