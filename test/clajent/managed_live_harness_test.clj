(ns clajent.managed-live-harness-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.process-test :as fixture]
            [clajent.claude-duplex-test :as claude-peer]
            [clajent.codex-connection-test :as codex-peer]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.codex-thread :as thread]))

(deftest managed-gate-and-plans-are-explicit-with-no-launch
  (with-redefs [live/live-enabled? (constantly false)]
    (doseq [provider [:claude :codex]]
      (is (= :live-tests-disabled
             (try (managed/run-smoke! provider)
                  (catch clojure.lang.ExceptionInfo e (:kind (ex-data e))))))))
  (let [id "c5bcce9c-3562-4d6f-b665-447d9b410333" launch (managed/claude-options "/tmp" id)
        settings (managed/thread-options "/tmp")]
    (is (= id (:session-id launch)))
    (is (= [] (:tools launch)))
    (is (some #{"--session-id"} (claude/argv launch)))
    (is (= "read-only" (get (thread/params settings) "sandbox")))
    (is (= ["app-server" "--listen" "stdio://"] (subvec (:argv (managed/codex-options "/tmp")) 0 3)))))

(deftest both-managed-harnesses-complete-with-synthetic-owned-children
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd {"managed" true "session" "c5bcce9c-3562-4d6f-b665-447d9b410333"
                               "turn_cases" [{"text" managed/marker} {"text" managed/marker}]}]
      (let [r (managed/exercise-claude! (assoc (managed/claude-options cwd "c5bcce9c-3562-4d6f-b665-447d9b410333")
                                              :binary claude-peer/binary) 2000)]
        (is (= :completed (:status r)))
        (is (= [0 1] (mapv :turn-index (:turns r))))
        (is (every? :marker-ok? (:turns r)))
        (is (every? :requested-id-matched? (:turns r)))
        (is (false? (:child-alive? r)))))
    (fixture/with-fixture [cwd {"turn_cases" [{"text" managed/marker}]}]
      (let [r (managed/exercise-codex! {:binary codex-peer/binary :cwd cwd} (managed/thread-options cwd) 2000)]
        (is (= :completed (:status r)))
        (is (true? (:initialized? r)))
        (is (= :started (:started-status r)))
        (is (every? :marker-ok? (:turns r)))
        (is (false? (:child-alive? r)))))))

(deftest managed-timeout-closes-child-and-retains-local-diagnostics-without-retry
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd {"managed" true "session" "c5bcce9c-3562-4d6f-b665-447d9b410333"
                               "turn_cases" [{"mode" "gated"}]}]
      (let [r (managed/exercise-claude!
               (assoc (managed/claude-options cwd "c5bcce9c-3562-4d6f-b665-447d9b410333")
                      :binary claude-peer/binary) 100)
            diagnostic (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :harness-timeout (get-in r [:error :kind])))
          (is (= :closed (:closed-phase r)))
          (is (false? (:child-alive? r)))
          (is (.exists diagnostic))
          (finally (.delete diagnostic)))))))
