(ns clajent.codex-turn-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clajent.codex-connection-test :as peer]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]))

(defn create! [conn cwd]
  (peer/init! conn cwd)
  (:thread (deref (:result (thread/start! conn {})) 2000 ::stuck)))

(defn create-experimental! [conn cwd]
  (connection/initialize! conn (assoc peer/client "capabilities" {"experimentalApi" true}) 2000)
  (fixture/wait-ready! cwd)
  (:thread (deref (:result (thread/start! conn {})) 2000 ::stuck)))

(defn cause [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest early-events-final-answer-and-unrelated-identity
  (peer/with-peer [conn cwd {}]
    (let [ref (create! conn cwd)
          prompt "λ\n$(literal)"
          op (turn/start! conn ref prompt)
          result (deref (:result op) 2000 ::stuck)
          messages (loop [xs []]
                     (if-let [x (turn/next-message! op 10)] (recur (conj xs x)) xs))]
      (is (= :written (:status @(:written op))))
      (is (= :ok (:status @(:ack op))))
      (is (= :started (:status @(:started op))))
      (is (= :completed (:status result)))
      (is (= "turn-1" (:turn-id result)))
      (is (= "Final fixture answer" (:text result)))
      (is (= "Part two" (get-in result [:native :partial-text])))
      (is (= [] (get-in result [:native :terminal "items"])))
      (is (= "final_answer" (get-in result [:native :final-item "phase"])))
      (is (= 5 (get-in result [:native :event-count])))
      (is (= 2 (count (filter #(= "turn/completed" (:method %)) messages))))
      (is (= prompt (get-in (last (peer/seen cwd)) ["params" "input" 0 "text"])))
      (is (= result @(:result op)))
      (is (= :completed (:phase (turn/snapshot op))))
      (is (= :ready (:phase (connection/snapshot conn)))))))

(deftest acknowledgement-is-not-completion-and-consumer-is-exclusive
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "gated"} {}]}]
    (let [ref (create! conn cwd)
          op (turn/start! conn ref "first")]
      (fixture/wait-file! cwd "turn-ready")
      (is (= :started (:status (deref (:started op) 2000 ::stuck))))
      (is (= ::waiting (deref (:result op) 30 ::waiting)))
      (is (= :busy (:kind (cause #(turn/start! conn ref "overlap")))))
      (is (= :busy (:kind (cause #(connection/next-message! conn 1)))))
      (is (= 1 (count (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))))
      (spit (io/file cwd "turn-release") "")
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (let [next-op (turn/start! conn ref "second")
            result (deref (:result next-op) 2000 ::stuck)]
        (is (= :completed (:status result)))
        (is (= "turn-2" (:turn-id result)))
        (is (= 2 (count (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))))))))

(deftest terminal-outcomes-do-not-promote-narration
  (doseq [[native expected reason text]
          [["failed" :failed :turn-failed "Part two"]
           ["interrupted" :interrupted nil "Part two"]
           ["completed" :failed :missing-final-answer ""]]]
    (peer/with-peer [conn cwd {"turn_cases" [{"status" native "omit_final" true} {}]}]
      (let [ref (create! conn cwd)
            result (deref (:result (turn/start! conn ref "run")) 2000 ::stuck)]
        (is (= expected (:status result)))
        (is (= reason (get-in result [:error :reason])))
        (is (= text (:text result)))
        (is (= native (get-in result [:native :terminal "status"])))
        (when (= native "failed")
          (is (= "synthetic turn failure" (get-in result [:error :native-error "message"]))))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (= :completed (:status (deref (:result (turn/start! conn ref "next")) 2000 ::stuck))))))))

(deftest connection-loss-before-and-after-ack
  (doseq [[mode text started] [["preack-eof" "" :closed] ["eof" "Part two" :started]]]
    (peer/with-peer [conn cwd {"turn_cases" [{"mode" mode}]}]
      (let [ref (create! conn cwd)
            op (turn/start! conn ref "run")
            result (deref (:result op) 3000 ::stuck)]
        (is (= :closed (:status result)))
        (is (= :eof (get-in result [:error :reason])))
        (is (= text (:text result)))
        (is (= started (:status (deref (:started op) 1000 ::stuck))))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (false? (fixture/fixture-alive? cwd)))))))

(deftest local-close-resolves-the-active-turn-without-native-interrupt-claims
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "gated"}]}]
    (let [ref (create! conn cwd)
          op (turn/start! conn ref "run")]
      (fixture/wait-file! cwd "turn-ready")
      (is (= :started (:status (deref (:started op) 2000 ::stuck))))
      (connection/close! conn)
      (let [result (deref (:result op) 2000 ::stuck)]
        (is (= :closed (:status result)))
        (is (= :local-close (get-in result [:error :reason])))
        (is (= "Part two" (:text result))))
      (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
      (is (false? (fixture/fixture-alive? cwd))))))

(deftest invalid-evidence-and-bounded-buffers-close-with-first-cause
  (doseq [[settings reason] [[{"status" "inProgress"} :invalid-terminal-status]
                            [{"text" 42} :invalid-agent-message]
                            [{"mode" "preack-flood"} :turn-pre-ack-overflow]
                            [{"mode" "side-flood"} :turn-message-overflow]]]
    (peer/with-peer [conn cwd {"turn_cases" [settings]}]
      (let [ref (create! conn cwd)
            op (turn/start! conn ref "run")
            result (deref (:result op) 3000 ::stuck)
            closed (deref (:done conn) 4000 ::stuck)]
        (is (= :failed (:status result)))
        (is (= reason (get-in result [:error :reason])))
        (is (= reason (get-in closed [:close-error :reason])))
        (is (false? (fixture/fixture-alive? cwd)))
        (is (= 1 (count (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))))))))

(deftest invalid-admission-and-ambiguous-start-fail-without-retry
  (peer/with-peer [conn cwd {}]
    (let [ref (create! conn cwd) before (count (peer/seen cwd))]
      (doseq [[r p] [[ref ""] [ref "\u0000"] [(assoc ref :provider :claude) "run"]
                     [(assoc ref :id "bad") "run"] [(assoc ref :connection-id "other") "run"]]]
        (is (= :invalid-input (:kind (cause #(turn/start! conn r p))))))
      (is (= before (count (peer/seen cwd))))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "valid")) 2000 ::stuck))))))
  (doseq [[settings reason] [[{"mode" "rpc-error"} :turn-start] [{"id" ""} :invalid-turn-id]]]
    (peer/with-peer [conn cwd {"turn_cases" [settings]}]
      (let [ref (create! conn cwd)
            op (turn/start! conn ref "run")
            result (deref (:result op) 3000 ::stuck)]
        (is (= :failed (:status result)))
        (is (= reason (get-in result [:error :reason])))
        (is (= :failed (:status (deref (:started op) 1000 ::stuck))))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (= 1 (count (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))))
        (is (false? (fixture/fixture-alive? cwd)))))))
