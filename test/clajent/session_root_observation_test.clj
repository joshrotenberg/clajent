(ns clajent.session-root-observation-test
  (:require [clojure.test :refer [deftest is]]
            [clajent.turn-request-test :as fixtures]
            [clajent.session :as session]
            [clajent.internal.session-data :as data]))

(defn- drain! [poll turn]
  (loop [frames []]
    (when (> (count frames) 512) (throw (ex-info "Fixture drain guard" {})))
    (let [r (poll turn 0)]
      (if (= :observed (:status r)) (recur (conj frames (get-in r [:native :frame]))) frames))))
(defn- roots [turn] (drain! session/next-root-observation! turn))
(defn- sides [turn] (drain! session/next-observation! turn))

(def tool-use
  {"type" "assistant" "session_id" "synthetic-session"
   "message" {"content" [{"type" "tool_use" "id" "toolu_1" "name" "Read" "input" {"file_path" "/λ"}}]}})

(deftest claude-root-frames-are-copied-without-changing-the-answer-or-side-queue
  (fixtures/with-session [h conn cwd :claude {"managed" true "turn_cases" [{"extra_events" [tool-use]}]} false]
    (let [turn (session/start-turn! h {:prompt "fixture root"})
          root (session/await-turn turn 2000)
          frames (roots turn)
          natives (mapv :native frames)
          side (mapv :native (sides turn))]
      (is (= :completed (:status root)))
      (is (= "Final managed answer" (:answer root)))
      (is (= ["assistant" "stream_event" "stream_event" "assistant" "result"] (mapv #(get % "type") natives)))
      (is (every? #(nil? (get % "parent_tool_use_id")) natives))
      (is (= tool-use (nth natives 3)) "the root tool_use block is observable")
      (is (= "Final managed answer" (get (peek natives) "result")))
      (is (not-any? (set natives) side) "each frame reaches one queue")
      (is (some #(= "CHILD NARRATION" (get-in % ["message" "content" 0 "text"])) side))
      (is (= {:limit 256 :dropped-count 0} (:root-queue (session/turn-snapshot turn))))
      (let [empty (session/next-root-observation! turn 1)]
        (is (= {:provider :claude :transport :claude-duplex :connection-id (:connection-id empty)
                :source :managed-root :status :empty} empty))))))

(deftest codex-root-frames-are-copied-and-command-items-stay-side
  (fixtures/with-session [h conn cwd :codex {"managed" true "turn_cases" [{"action_type" "commandExecution"}]} false]
    (let [turn (session/start-turn! h {:prompt "fixture root"})
          root (session/await-turn turn 2000)
          frames (roots turn)
          side (sides turn)
          observation-check (data/checker data/side-observation)]
      (is (= :completed (:status root)))
      (is (= "Final fixture answer" (:answer root)))
      (is (= ["item/completed" "item/agentMessage/delta" "item/agentMessage/delta" "item/completed" "turn/completed"]
             (mapv :method frames)))
      (is (= ["commentary" "final_answer"]
             (keep #(get-in % [:params "item" "phase"]) frames)))
      (is (some #(and (= "item/started" (:method %)) (= "commandExecution" (get-in % [:params "item" "type"]))) side)
          "a command item reaches next-observation!")
      (is (not-any? (set frames) side))
      (is (= {:limit 256 :dropped-count 0} (:root-queue (session/turn-snapshot turn))))
      (is (nil? (observation-check (assoc (session/next-root-observation! turn 0) :source :managed-root)))))))

(deftest root-overflow-counts-drops-and-never-fails-the-turn
  (doseq [[provider settings expected-roots]
          [[:claude {"stream_flood" 300} 304]
           [:codex {"delta_flood" 300} 305]]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [settings]} false]
      ;; The fixture sleeps 5 ms per flood frame; macOS runners stretch those
      ;; sleeps well past 5 s for 300 frames, so the waits allow 30 s.
      (let [turn (session/start-turn! h {:prompt "fixture root flood"})
            root (session/await-turn turn 30000)]
        (is (= :completed (:status root)))
        (is (= {:limit 256 :dropped-count (- expected-roots 256)} (:root-queue (session/turn-snapshot turn))))
        (is (= 256 (count (roots turn))))
        (is (= :completed (:status (session/await-turn turn 1))))
        (is (= :completed (:status (session/await-turn (session/start-turn! h {:prompt "reuse"}) 30000)))
            "the session stays usable")))))

(deftest root-polls-validate-budgets-and-handles
  (doseq [turn [nil {} {:native {:frame {}}}]]
    (is (= [:turn] (:path (fixtures/error #(session/next-root-observation! turn 0))))))
  (fixtures/with-session [h conn cwd :claude {"managed" true} false]
    (let [turn (session/start-turn! h {:prompt "fixture root"})]
      (session/await-turn turn 2000)
      (doseq [budget [nil false -1 1.5 (inc (bigint Integer/MAX_VALUE))]]
        (is (= {:kind :invalid-input :path [:timeout-ms] :reason :invalid-value}
               (fixtures/error #(session/next-root-observation! turn budget))))))))
