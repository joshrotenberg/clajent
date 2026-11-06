(ns clajent.codex-steer-live-harness-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [clojure.java.io :as io]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-steer-live-support :as steer]
            [clajent.process-test :as fixture]
            [clajent.codex-connection-test :as peer]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as turn]))

(def marker "CLAJENT_STEER_synthetic-λ")
(def settings {"turn_cases" [{"mode" "controlled" "text" marker} {"text" managed/marker}]
               "control_cases" [{"complete_after_ack" true}]})
(def diagnostics (atom []))
(use-fixtures :each (fn [test] (reset! diagnostics [])
                      (try (test) (finally (doseq [file @diagnostics] (.delete (io/file file)))))))
(defn exercise! [cwd timeout]
  (let [r (steer/exercise! {:binary peer/binary :cwd cwd} (steer/thread-options cwd) marker timeout)]
    (when-let [file (:diagnostic-file r)] (swap! diagnostics conj file)) r))
(defn control-methods [cwd]
  (filterv #{"turn/start" "turn/steer" "turn/interrupt" "thread/queue/add"}
           (mapv #(get % "method") (peer/seen cwd))))

(deftest exact-gate-and-no-edit-plans
  (with-redefs [live/live-enabled? (constantly false)
                connection/open! (fn [_] (throw (AssertionError. "Must not launch")))]
    (doseq [f [steer/run-smoke! #(exercise! "/tmp" 1000)]]
      (is (= :live-tests-disabled (try (f) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e))))))))
  (is (not (str/includes? steer/generation-prompt marker)))
  (is (str/includes? (steer/steer-prompt marker) marker))
  (is (= "read-only" (:sandbox (managed/thread-options "/tmp"))))
  (is (= "never" (:approval-policy (managed/thread-options "/tmp"))))
  (is (= "user" (:approvals-reviewer (steer/thread-options "/tmp")))))

(deftest active-steer-effects-and-same-thread-new-turn-reuse
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (let [send turn/steer!]
        (with-redefs [turn/steer! (fn [conn op prompt]
                                  (is (seq (:text-preview (turn/snapshot op))))
                                  (is (not (realized? (:result op))))
                                  (send conn op prompt))]
          (let [r (exercise! cwd 2000)
                wire (get (first (filter #(= "turn/steer" (get % "method")) (peer/seen cwd))) "params")]
            (is (= :completed (:status r)))
            (is (= :acknowledged (:control-status r)))
            (is (true? (:control-turn-matched? r)))
            (is (true? (:terminal-scoped? r)))
            (is (true? (:steered-marker-ok? r)))
            (is (true? (:reuse-marker-ok? r)))
            (is (true? (:reuse-thread-matched? r)))
            (is (true? (:reuse-distinct-turn? r)))
            (is (= :started (:reuse-started-status r)))
            (is (true? (:reuse-start-matched? r)))
            (is (= "completed" (:reuse-native-status r)))
            (is (= "effective-fixture-model" (get-in r [:observed-thread-settings "model"])))
            (is (= :unknown (:effective-model r)))
            (let [saved (edn/read-string (slurp (:diagnostic-file r)))]
              (is (= (:requested-thread-settings r) (get-in saved [:report :requested-thread-settings])))
              (is (some #(= :acknowledged (:status %)) (:trace saved)))
              (is (= 2 (count (filter #(= :completed (:status %)) (:trace saved))))))
            (is (= {"threadId" (:thread-id r) "expectedTurnId" (:turn-id r)
                    "input" [{"type" "text" "text" (steer/steer-prompt marker)}]} wire))
            (is (= ["turn/start" "turn/steer" "turn/start"] (control-methods cwd)))
            (is (= :closed (:closed-phase r)))
            (is (false? (:child-alive? r)))))))))

(deftest acknowledged-with-wrong-answer-fails-without-reuse
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc-in settings ["turn_cases" 0 "text"] "wrong")]
      (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :acknowledged (:control-status r)))
          (is (= :completed (:terminal-status r)))
          (is (false? (:steered-marker-ok? r)))
          (is (= :acceptance (get-in r [:error :kind])))
          (is (nil? (:reuse-status r)))
          (is (= ["turn/start" "turn/steer"] (control-methods cwd)))
          (is (false? (:child-alive? r)))
          (is (.exists file))
          (finally (.delete file)))))))

(deftest acknowledgment-without-terminal-times-out-with-no-fallback
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc settings "control_cases" [{}])]
      (let [r (exercise! cwd 500) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :acknowledged (:control-status r)))
          (is (= :harness-timeout (get-in r [:error :kind])))
          (is (nil? (:reuse-status r)))
          (is (= ["turn/start" "turn/steer"] (control-methods cwd)))
          (is (false? (:child-alive? r)))
          (finally (.delete file)))))))

(deftest rpc-control-rejection-keeps-failure-and-does-not-retry
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc settings "control_cases" [{"mode" "rpc-error"}])]
      (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (= :failed (:control-status r)))
          (is (= :rpc (get-in r [:error :kind])))
          (is (nil? (:terminal-status r)))
          (is (= ["turn/start" "turn/steer"] (control-methods cwd)))
          (is (false? (:child-alive? r)))
          (finally (.delete file)))))))

(deftest already-completed-is-not-exercised-and-never-steers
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
              (is (= ["turn/start"] (control-methods cwd)))
              (is (false? (:child-alive? r)))
              (finally (.delete file)))))))))


(deftest failed-reuse-remains-failed-without-third-start
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [case [{"text" "wrong"} {"text" managed/marker "status" "failed"}]]
      (fixture/with-fixture [cwd (assoc-in settings ["turn_cases" 1] case)]
        (let [r (exercise! cwd 2000)]
          (is (= :failed (:status r)))
          (is (true? (:steered-marker-ok? r)))
          (is (= ["turn/start" "turn/steer" "turn/start"] (control-methods cwd)))
          (is (false? (:child-alive? r)))
          (is (.exists (io/file (:diagnostic-file r)))))))))
