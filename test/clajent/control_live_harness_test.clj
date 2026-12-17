(ns clajent.control-live-harness-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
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
(def diagnostics (atom []))
(use-fixtures :each (fn [test] (reset! diagnostics [])
                      (try (test) (finally (doseq [file @diagnostics] (.delete (io/file file)))))))
(defn exercise! [settings timeout]
  (let [r (control/exercise! settings timeout)]
    (when-let [file (:diagnostic-file r)] (swap! diagnostics conj file)) r))
(defn launch [cwd]
  (assoc (managed/claude-options cwd id) :binary peer/binary :include-partial-messages true))
(defn input-frames [cwd]
  (mapv json/read-str (str/split-lines (slurp (io/file cwd "seen.jsonl")))))

(deftest control-gate-no-launch
  (with-redefs [live/live-enabled? (constantly false)
                claude/open! (fn [_] (throw (AssertionError. "Must not launch")))]
    (doseq [f [control/run-smoke! #(exercise! (launch "/tmp") 1000)]]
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
          (let [r (exercise! (launch cwd) 2000)]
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
            (is (true? (:control-target-matched? r)))
            (is (true? (:terminal-scoped? r)))
            (is (true? (:root-error-settled? r)))
            (is (true? (:reuse-connection-matched? r)))
            (is (true? (:reuse-next-index? r)))
            (is (true? (:reuse-root-success? r)))
            (is (= id (get-in r [:observed-init "session_id"])))
            (let [saved (edn/read-string (slurp (:diagnostic-file r)))]
              (is (= [:opened :active :written :acknowledged :terminal :reuse :closed]
                     (mapv :stage (remove #(= :side (:stage %)) (:trace saved)))))
              (is (= (launch cwd) (get-in saved [:report :requested-settings]))))
            (is (= ["user" "control_request" "user"] (mapv #(get % "type") (input-frames cwd))))
            (is (false? (:child-alive? r)))))))))

(deftest ack-without-root-terminal-does-not-attempt-reuse-or-retry
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (let [r (exercise! (launch cwd) 500) file (io/file (:diagnostic-file r))]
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
          (let [r (exercise! (launch cwd) 1000) file (io/file (:diagnostic-file r))]
            (try
              (is (= :failed (:status r)))
              (is (= :not-exercised (get-in r [:error :kind])))
              (is (nil? (:control-status r)))
              (is (= ["user"] (mapv #(get % "type") (input-frames cwd))))
              (is (false? (:child-alive? r)))
              (finally (.delete file)))))))))


(deftest acknowledged-natural-success-or-other-error-does-not-reuse
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [[subtype error?] [["success" false] ["error_max_turns" true]]]
      (fixture/with-fixture [cwd (assoc settings "controlled_terminal" {"subtype" subtype "is_error" error?})]
        (let [interrupt turn/interrupt! finisher (atom nil)]
          (with-redefs [turn/interrupt! (fn [conn op]
                                        (let [c (interrupt conn op)]
                                          (reset! finisher (future @(:result c) (spit (io/file cwd "finish-turn") ""))) c))]
            (let [r (exercise! (launch cwd) 2000)]
              (when @finisher @@finisher)
              (is (= :failed (:status r)))
              (is (= :acknowledged (:control-status r)))
              (is (= :interrupt-terminal (get-in r [:error :reason])))
              (is (false? (:root-error-settled? r)))
              (is (nil? (:reuse-status r)))
              (is (= ["user" "control_request"] (mapv #(get % "type") (input-frames cwd))))
              (is (false? (:child-alive? r))))))))))

(deftest observation-overflow-fails-without-reuse
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (with-redefs [turn/next-message! (fn [& _] {:type :event :native {"type" "future_event"}})]
        ;; The trace limit ends the run; a slow macOS runner took over 2 s to reach it.
        (let [r (exercise! (launch cwd) 10000) saved (edn/read-string (slurp (:diagnostic-file r)))]
          (is (= :failed (:status r)))
          (is (= :trace-limit (get-in r [:error :reason])))
          (is (nil? (:reuse-status r)))
          (is (= 1 (count (filter #(= "user" (get % "type")) (input-frames cwd)))))
          (is (<= (count (:trace saved)) 2050))
          (is (false? (:child-alive? r))))))))

(deftest launch-failure-does-not-request-control-or-reuse
  (with-redefs [live/live-enabled? (constantly true)
                claude/open! (fn [& _] (throw (ex-info "Synthetic launch failure" {:kind :launch :reason :fixture})))]
    (let [r (exercise! (launch "/tmp") 2000)]
      (is (= :failed (:status r)))
      (is (= :launch (get-in r [:error :kind])))
      (is (= :not-opened (:closed-phase r)))
      (is (nil? (:control-status r)))
      (is (nil? (:reuse-status r)))
      (is (.exists (io/file (:diagnostic-file r)))))))

(deftest wrong-reuse-marker-remains-failed-without-third-turn
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc-in settings ["turn_cases" 1 "text"] "wrong")]
      (let [interrupt turn/interrupt! finisher (atom nil)]
        (with-redefs [turn/interrupt! (fn [conn op]
                                      (let [c (interrupt conn op)]
                                        (reset! finisher (future @(:result c) (spit (io/file cwd "finish-turn") ""))) c))]
          (let [r (exercise! (launch cwd) 2000)]
            (when @finisher @@finisher)
            (is (= :failed (:status r)))
            (is (true? (:root-error-settled? r)))
            (is (false? (:reuse-marker-ok? r)))
            (is (= ["user" "control_request" "user"] (mapv #(get % "type") (input-frames cwd))))
            (is (false? (:child-alive? r)))))))))
