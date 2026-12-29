(ns clajent.claude-turn-test
  (:require [clojure.string]
            [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.claude-duplex-test :as peer]
            [clajent.process-test :as fixture]
            [clajent.internal.claude-duplex :as duplex]
            [clajent.internal.claude-turn :as turn]))

(defn seen [cwd]
  (mapv json/read-str (clojure.string/split-lines (slurp (io/file cwd "seen.jsonl")))))

(deftest root-session-final-answer-and-exclusive-turn
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "gated"}]} true]
    (let [prompt "λ\n$(literal)" op (turn/start! conn prompt)]
      (fixture/wait-file! cwd "turn-ready")
      (is (= :written (:status (deref (:written op) 2000 ::stuck))))
      (is (= {:provider :claude :id "synthetic-session"
              :connection-id (:connection-id (duplex/snapshot conn))}
             (deref (:session op) 2000 ::stuck)))
      (is (= ::waiting (deref (:result op) 30 ::waiting)))
      (is (= :busy (:kind (peer/cause #(turn/start! conn "overlap")))))
      (is (= :busy (:kind (peer/cause #(duplex/next-message! conn 1)))))
      (is (= :busy (:kind (peer/cause #(duplex/write! conn {"type" "user"})))))
      (is (= [{"type" "user" "message" {"role" "user" "content" prompt} "parent_tool_use_id" nil}]
             (seen cwd)))
      (spit (io/file cwd "turn-release") "")
      (let [result (deref (:result op) 2000 ::stuck)
            frames (loop [xs []]
                     (if-let [frame (turn/next-message! op 10)] (recur (conj xs frame)) xs))]
        (is (= :completed (:status result)))
        (is (= "Final managed answer" (:text result)))
        (is (= "Root partial" (get-in result [:native :partial-text])))
        (is (= "synthetic-session" (get-in result [:session :id])))
        (is (= 0 (:turn-index result)))
        (is (= 4 (get-in result [:native :event-count])))
        (is (= 4 (:event-count (turn/snapshot op))))
        (is (= 2 (count (filter #(= "result" (:event-type %)) frames))))
        (is (= 1 (count (filter #(= :control-request (:type %)) frames))))
        (is (= :completed (:phase (turn/snapshot op))))
        (is (= result @(:result op)))
        (is (= :ready (:phase (duplex/snapshot conn))))))))

(deftest sequential-reuse-retains-local-index-and-ignores-known-terminal-replay
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{} {"repeat_previous" true "text" "Second answer"}]} false]
    (let [first-op (turn/start! conn "first")
          first-result (deref (:result first-op) 2000 ::stuck)
          frozen (turn/snapshot first-op)
          next-op (turn/start! conn "second")
          next-result (deref (:result next-op) 2000 ::stuck)]
      (is (= :completed (:status first-result)))
      (is (= :completed (:status next-result)))
      (is (= "Second answer" (:text next-result)))
      (is (= 1 (:turn-index next-result)))
      (is (= (:session first-result) (:session next-result)))
      (is (= "terminal-2" (get-in next-result [:native :terminal "uuid"])))
      (is (= 3 (count (filter #(= "result" (:event-type %))
                              (loop [xs []]
                                (if-let [frame (turn/next-message! next-op 10)] (recur (conj xs frame)) xs))))))
      (is (= frozen (turn/snapshot first-op)))
      (is (= 2 (count (seen cwd)))))))

(deftest pre-admission-orphan-terminal-cannot-complete-the-new-turn
  (peer/with-peer [conn cwd {"managed" true "orphan_result" true} false]
    (fixture/wait-file! cwd "orphan-sent")
    (loop [n 0]
      (when (< (:queued-messages (duplex/snapshot conn)) 4)
        (when (> n 300) (throw (ex-info "Orphan frame gate not reached" {})))
        (Thread/sleep 5) (recur (inc n))))
    (let [op (turn/start! conn "fresh") result (deref (:result op) 2000 ::stuck)]
      (is (= :completed (:status result)))
      (is (= "Final managed answer" (:text result)))
      (is (= "terminal-1" (get-in result [:native :terminal "uuid"])))
      (is (some #(= "ORPHAN" (get-in % [:native "result"]))
                (loop [xs []]
                  (if-let [frame (turn/next-message! op 10)] (recur (conj xs frame)) xs)))))))

(deftest settled-provider-error-and-missing-answer-do-not-promote-partial-text
  (doseq [[settings reason] [[{"is_error" true "subtype" "error_during_execution" "text" "native failure"} :turn-failed]
                            [{"omit_result" true} :missing-final-answer]
                            [{"text" 42} :missing-final-answer]]]
    (peer/with-peer [conn cwd {"managed" true "turn_cases" [settings {}]} false]
      (let [op (turn/start! conn "first") result (deref (:result op) 2000 ::stuck)]
        (is (= :failed (:status result)))
        (is (= reason (get-in result [:error :reason])))
        (is (= (if (= reason :turn-failed) "native failure" "") (:text result)))
        (is (= "Root partial" (get-in result [:native :partial-text])))
        (when (= reason :turn-failed)
          (is (= ["synthetic provider failure"] (get-in result [:error :native-errors]))))
        (is (= :ready (:phase (duplex/snapshot conn))))
        (is (= :completed (:status (deref (:result (turn/start! conn "next")) 2000 ::stuck))))))))

(deftest invalid-identity-and-terminal-shapes-close-without-retry
  (doseq [[settings reason] [[{"omit_init" true} :missing-observed-session]
                            [{"session" ""} :invalid-session-id]
                            [{"turn_cases" [{"mode" "changed-init"}]} :session-changed]
                            [{"turn_cases" [{"omit_session" true}]} :missing-terminal-session]
                            [{"turn_cases" [{"is_error" nil}]} :invalid-terminal]
                            [{"turn_cases" [{"mode" "side-flood"}]} :turn-message-overflow]]]
    (peer/with-peer [conn cwd (assoc settings "managed" true) false]
      (let [op (turn/start! conn "run") result (deref (:result op) 3000 ::stuck)
            terminal (deref (:done conn) 4000 ::stuck)]
        (is (= :failed (:status result)))
        (is (= reason (get-in result [:error :reason])))
        (is (= reason (get-in terminal [:close-error :reason])))
        (is (realized? (:session op)))
        (is (false? (fixture/fixture-alive? cwd)))
        (is (<= (count (seen cwd)) 1))))))

(deftest eof-and-local-close-retain-root-partial-and-resolve-waits
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "eof"}]} false]
    (let [op (turn/start! conn "run") result (deref (:result op) 3000 ::stuck)]
      (is (= :closed (:status result)))
      (is (= :eof (get-in result [:error :reason])))
      (is (= "Root partial" (:text result)))
      (is (= "synthetic-session" (get-in result [:session :id])))
      (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
      (is (false? (fixture/fixture-alive? cwd)))))
  (peer/with-peer [conn cwd {"managed" true "turn_cases" [{"mode" "gated"}]} false]
    (let [op (turn/start! conn "run")]
      (fixture/wait-file! cwd "turn-ready")
      ;; turn-ready means the fixture wrote the partial, not that the reader has
      ;; queued it; a local close drops frames read after it. Wait for the turn
      ;; to see the partial before closing.
      (loop [n 0]
        (when (and (not= "Root partial" (:text-preview (turn/snapshot op))) (< n 400))
          (Thread/sleep 5) (recur (inc n))))
      (duplex/close! conn)
      (let [result (deref (:result op) 2000 ::stuck)]
        (is (= :closed (:status result)))
        (is (= :local-close (get-in result [:error :reason])))
        (is (= "Root partial" (:text result))))
      (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
      (is (false? (fixture/fixture-alive? cwd))))))

(deftest invalid-admission-leaves-the-connection-reusable
  (peer/with-peer [conn cwd {"managed" true} false]
    (doseq [prompt [nil "" " " "\u0000"]]
      (is (= :invalid-input (:kind (peer/cause #(turn/start! conn prompt))))))
    (is (= :invalid-input (:kind (peer/cause #(turn/start! {:transport :codex-app-server} "run")))))
    (is (not (.exists (io/file cwd "seen.jsonl"))))
    (let [rejected (peer/cause #(turn/start! conn (apply str (repeat 1048576 "x"))))]
      (is (= :write-too-large (:reason rejected))))
    (is (= :completed (:status (deref (:result (turn/start! conn "valid")) 2000 ::stuck))))))
