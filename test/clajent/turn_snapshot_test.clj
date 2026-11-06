(ns clajent.turn-snapshot-test
  (:require [clajent.process-test]
            [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clajent.turn-request-test :as fixtures]
            [clajent.session-result-test :as no-effects]
            [clajent.session-turn-test :as turns]
            [clajent.session-observation-test :as observation]
            [clajent.session-control-test :as controls]
            [clajent.internal.session :as session]
            [clajent.internal.claude-turn :as claude]
            [clajent.internal.codex-turn :as codex]))

(deftest running-preview-is-bounded-read-only-and-distinct-from-root-answer
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "controlled"} {}]} false]
      (let [[turn native] (controls/start-active! provider h cwd)
            before-state @(:state native) before-consumer @(:consumer conn)
            before-queue (vec (:messages native)) before-wire (turns/inputs provider cwd)
            s (no-effects/no-new-effects
                (with-redefs [claude/next-message! (fn [& _] (throw (AssertionError. "No queue read")))
                              codex/next-message! (fn [& _] (throw (AssertionError. "No queue read")))]
                  (session/turn-snapshot turn)))]
        (is (= :local-native-state (:source s)))
        (is (= :running (:phase s)))
        (is (false? (:result-realized? s)))
        (is (= (:text-preview before-state) (:text-preview s)))
        (is (not (str/blank? (:text-preview s))))
        (is (<= (count (:text-preview s)) 240))
        (is (= (case provider :claude :claude-permission :codex :codex-command-approval) (get-in s [:callbacks :kind])))
        (is (= before-state @(:state native)))
        (is (= before-consumer @(:consumer conn)))
        (is (= before-queue (vec (:messages native))))
        (is (= before-wire (turns/inputs provider cwd)))
        (is (not (contains? s :answer)))
        (is (not (contains? s :request)))
        (controls/finish! provider conn cwd)
        (is (= :completed (:status (session/await-turn turn 2000))))
        (let [settled (session/turn-snapshot turn) reuse (session/start-turn! h {:prompt "reuse"})]
          (is (true? (:result-realized? settled)))
          (is (= :completed (:phase settled)))
          (is (true? (get-in settled [:callbacks :closed?])))
          (is (= :completed (:status (session/await-turn reuse 2000))))
          (is (= (:identity settled) (:identity (session/turn-snapshot turn))))
          (session/close! h)
          (is (= :completed (:phase (session/turn-snapshot turn))))
          (is (false? (get-in (session/turn-snapshot turn) [:connection :alive?]))))))))

(deftest completed-local-phase-can-precede-result-promise-delivery
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "gated"}]} false]
      (let [[turn native] (observation/start-captured! provider h)
            root (:result native) entered (promise) release (promise) send clojure.core/deliver]
        (clajent.process-test/wait-file! cwd "turn-ready")
        (with-redefs [clojure.core/deliver (fn [p value]
                                          (when (identical? p root) (send entered true) @release)
                                          (send p value))]
          (try
            (spit (io/file cwd "turn-release") "")
            (is (= true (deref entered 2000 ::stuck)))
            (let [s (session/turn-snapshot turn)]
              (is (= :completed (:phase s)))
              (is (false? (:result-realized? s)))
              (is (= :pending (:status (session/await-turn turn 1)))))
            (send release true)
            (is (= :completed (:status (session/await-turn turn 2000))))
            (is (true? (:result-realized? (session/turn-snapshot turn))))
            (finally (send release true))))))))

(deftest starting-before-native-ack-keeps-observed-turn-unknown
  (fixtures/with-session [h conn cwd :codex {"turn_cases" [{"mode" "preack-gated"}]} false]
    (let [turn (session/start-turn! h {:prompt "starting"})]
      (clajent.process-test/wait-file! cwd "before-turn-ack")
      (let [s (session/turn-snapshot turn)]
        (is (= :starting (:phase s)))
        (is (false? (:result-realized? s)))
        (is (= "" (:text-preview s)))
        (is (= {:status :unknown} (get-in s [:identity :native-turn-id])))
        (is (= :known (get-in s [:identity :observed :status]))))
      (spit (io/file cwd "start-release") "")
      (is (= :completed (:status (session/await-turn turn 2000)))))))

(deftest failed-interrupted-and-closed-snapshots-preserve-native-local-status
  (doseq [[provider case expected] [[:claude {"is_error" true "subtype" "error_during_execution"} :failed]
                                   [:codex {"status" "failed" "omit_final" true} :failed]
                                   [:codex {"status" "interrupted" "omit_final" true} :interrupted]
                                   [:claude {"mode" "eof"} :closed] [:codex {"mode" "preack-eof"} :closed]]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [case]} false]
      (let [turn (session/start-turn! h {:prompt "fixture status"}) root (session/await-turn turn 2000)
            s (session/turn-snapshot turn)]
        (is (= expected (:status root) (:phase s)))
        (is (true? (:result-realized? s)))
        (is (zero? (get-in s [:callbacks :pending-count])))
        (is (true? (get-in s [:callbacks :closed?])))
        (is (not (contains? s :answer)))))))

(deftest callback-counts-do-not-expose-or-respond-to-native-requests
  (doseq [provider [:claude :codex]]
    (let [case (case provider :claude {"mode" "controlled" "permissions" [{"id" "PRIVATE_CALLBACK"}]}
                             :codex {"mode" "controlled" "approvals" [{"id" "PRIVATE_CALLBACK"}]})]
      (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [case]} false]
        (let [[turn _native] (observation/start-captured! provider h)]
          (loop [n 0]
            (when-not (pos? (get-in (session/turn-snapshot turn) [:callbacks :pending-count]))
              (when (> n 400) (throw (ex-info "Pending callback missing" {})))
              (Thread/sleep 5) (recur (inc n))))
          (let [s (session/turn-snapshot turn)]
            (is (= 1 (get-in s [:callbacks :observed-count])))
            (is (= 1 (get-in s [:callbacks :pending-count])))
            (is (zero? (get-in s [:callbacks :admitted-count])))
            (is (not (str/includes? (pr-str s) "PRIVATE_CALLBACK")))
            (is (= 1 (count (turns/inputs provider cwd)))))
          (controls/finish! provider conn cwd)
          (session/await-turn turn 2000)
          (is (zero? (get-in (session/turn-snapshot turn) [:callbacks :pending-count]))))))))

(deftest identity-and-error-bounds-preserve-native-domain-without-leaks
  (let [sid (apply str (repeat 2048 "λ"))]
    (fixtures/with-session [h conn cwd :claude {"managed" true "session" sid} false]
      (let [turn (session/start-turn! h {:prompt "fixture"})]
        (session/await-turn turn 2000)
        (is (= {:status :withheld :reason :identity-too-large :observed-length 2048}
               (get-in (session/turn-snapshot turn) [:identity :observed]))))))
  (fixtures/with-session [h conn cwd :codex {} false]
    (let [turn (session/start-turn! h {:prompt "fixture"}) snapshot codex/snapshot
          secret (apply str (repeat 10000 "private"))]
      (session/await-turn turn 2000)
      (with-redefs [codex/snapshot (fn [op] (assoc (snapshot op) :error {:kind :rpc :reason secret :rpc-code -32000 :resource h}
                                               :unknown secret))]
        (let [s (session/turn-snapshot turn)]
          (is (= {:kind :rpc :reason :turn-result :transport :codex-app-server :rpc-code -32000} (:error s)))
          (is (not (str/includes? (pr-str s) secret)))
          (is (not (contains? s :unknown)))))
      (with-redefs [codex/snapshot (fn [op] (assoc (snapshot op) :text-preview secret))]
        (let [e (turns/error #(session/turn-snapshot turn))]
          (is (= :contract (:kind e)))
          (is (= [:text-preview] (:path e)))
          (is (not (str/includes? (pr-str e) secret)))))))
  (doseq [value [nil {} {:provider :claude}]]
    (is (= [:turn] (:path (turns/error #(session/turn-snapshot value)))))))
