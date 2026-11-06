(ns clajent.session-result-test
  (:require [clajent.process-test]
            [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clajent.turn-request-test :as fixtures]
            [clajent.session-turn-test :as turns]
            [clajent.internal.session :as session]
            [clajent.internal.session-data :as data]
            [clajent.internal.codex-turn :as codex-turn]
            [clajent.internal.claude-turn :as claude-turn]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.process :as process]))

(defmacro no-new-effects [& body]
  `(with-redefs [stdio/claim-messages! (fn [& _#] (throw (AssertionError. "No new lease")))
                 stdio/send! (fn [& _#] (throw (AssertionError. "No new write")))
                 connection/request! (fn [& _#] (throw (AssertionError. "No RPC")))
                 process/daemon! (fn [& _#] (throw (AssertionError. "No worker")))
                 codex-turn/start! (fn [& _#] (throw (AssertionError. "No new start")))
                 claude-turn/start! (fn [& _#] (throw (AssertionError. "No new start")))] ~@body))

(deftest waiting-on-receipts-never-produces-completion-or-effects
  (doseq [provider [:claude :codex]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "gated"} {}]} false]
      (let [op (session/start-turn! h {:prompt "first"}) signals (:native (session/turn-signals op))]
        (clajent.process-test/wait-file! cwd "turn-ready")
        (deref (or (:session-context signals) (:observed-turn signals)) 2000 ::stuck)
        (no-new-effects
          (dotimes [_ 2]
            (is (= {:status :pending :wait-status :expired :provider provider
                    :transport (case provider :claude :claude-duplex :codex :codex-app-server)}
                   (session/await-turn op 10)))))
        (is (not (realized? (:result signals))))
        (is (= 1 (count (turns/inputs provider cwd))))
        (spit (io/file cwd "turn-release") "")
        (let [r (session/await-turn op 2000) native @(:result signals)
              next-op (session/start-turn! h {:prompt "explicit reuse"}) next-r (session/await-turn next-op 2000)]
          (is (= :completed (:status r) (:status next-r)))
          (is (= (:text native) (:answer r)))
          (is (nil? (:error r)))
          (is (nil? ((data/checker data/turn-result) r)))
          (is (= (:connection-id @(:state conn)) (get-in r [:identity :observed :connection-id])))
          (is (= r (session/await-turn op 1))) ; old result never adopts next turn state
          (is (= 2 (count (turns/inputs provider cwd))))
          (if (= provider :claude)
            (do (is (= {:status :unknown} (get-in r [:identity :native-turn-id])))
                (is (= [0 1] (mapv #(get-in % [:identity :local-turn-index]) [r next-r])))
                (is (= :managed-init (get-in r [:identity :observed :source]))))
            (do (is (= ["turn-1" "turn-2"] (mapv #(get-in % [:identity :native-turn-id :id]) [r next-r])))
                (is (nil? (get-in r [:identity :local-turn-index])))
                (is (= :start-ack (get-in r [:identity :native-turn-id :source]))))))))))

(deftest failed-missing-final-and-interrupted-text-is-never-an-answer
  (doseq [[provider case expected reason]
          [[:claude {"is_error" true "subtype" "error_during_execution" "text" "opaque native failure"} :failed :turn-failed]
           [:claude {"omit_result" true} :failed :missing-final-answer]
           [:codex {"status" "failed" "omit_final" true} :failed :turn-failed]
           [:codex {"status" "completed" "omit_final" true} :failed :missing-final-answer]
           [:codex {"status" "interrupted" "omit_final" true} :interrupted nil]]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [case {}]} false]
      (let [op (session/start-turn! h {:prompt "first"}) r (session/await-turn op 2000)
            raw @(get-in (session/turn-signals op) [:native :result])]
        (is (= expected (:status r)))
        (is (nil? (:answer r)))
        (is (= (:text raw) (:partial-text r)))
        (is (= reason (get-in r [:error :reason])))
        (is (not (contains? r :native)))
        (is (not (contains? r :usage)))
        (is (not (contains? r :cost-usd)))
        (is (nil? ((data/checker data/turn-result) r)))
        (is (= :completed (:status (session/await-turn (session/start-turn! h {:prompt "reuse"}) 2000))))))))

(deftest closure-retains-partial-and-missing-native-ID-without-adoption
  (doseq [[provider mode] [[:claude "eof"] [:codex "eof"] [:codex "preack-eof"]]]
    (fixtures/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" mode}]} false]
      (let [op (session/start-turn! h {:prompt "first"}) r (session/await-turn op 2000)
            raw @(get-in (session/turn-signals op) [:native :result])]
        (is (= :closed (:status r)))
        (is (nil? (:answer r)))
        (is (= (:text raw) (:partial-text r)))
        (is (nil? ((data/checker data/turn-result) r)))
        (when (= mode "preack-eof") (is (= {:status :unknown} (get-in r [:identity :native-turn-id]))))
        (is (= :closed (:status (session/close! h))))))))

(deftest exact-answer-and-withheld-session-ID-do-not-change-native-domain
  (let [sid (apply str (repeat 2048 "λ")) answer " \nλ\u0000{\"literal\":false}\n "]
    (fixtures/with-session [h conn cwd :claude {"managed" true "session" sid "turn_cases" [{"text" answer}]} false]
      (let [op (session/start-turn! h {:prompt "first"}) r (session/await-turn op 2000)]
        (is (= :completed (:status r)))
        (is (= answer (:answer r)))
        (is (= {:status :withheld :reason :identity-too-large :observed-length 2048}
               (get-in r [:identity :observed])))
        (is (= sid (get-in @(get-in (session/turn-signals op) [:native :result]) [:session :id])))
        (is (not (str/includes? (pr-str (:identity r)) sid)))))))

(deftest invalid-waits-and-handles-have-no-native-effects
  (doseq [op [nil {} {:native {:result (promise)}}]]
    (is (= [:turn] (:path (turns/error #(session/await-turn op 1))))))
  (fixtures/with-session [h conn cwd :codex {"turn_cases" [{"mode" "gated"}]} false]
    (let [op (session/start-turn! h {:prompt "first"})]
      (no-new-effects
        (doseq [budget [nil false 0 -1 1.5 (inc (bigint Integer/MAX_VALUE))]]
          (is (= {:kind :invalid-input :path [:timeout-ms] :reason :invalid-value}
                 (turns/error #(session/await-turn op budget))))))
      (spit (io/file cwd "turn-release") "")
      (is (= :completed (:status (session/await-turn op 2000)))))))

(deftest bounded-errors-and-malformed-results-do-not-leak-native-data
  (fixtures/with-session [h conn cwd :codex {} false]
    (let [secret (apply str (repeat 10000 "private")) native-result (promise)
          op (with-redefs [codex-turn/start! (fn [& _] {:result native-result :written (promise) :ack (promise) :started (promise)})]
               (session/start-turn! h {:prompt "literal"}))]
      (deliver native-result {:status :failed :text "partial" :error {:kind :rpc :reason secret
                          :rpc-error {"code" -32600 "message" secret} :resource h}})
      (let [r (session/await-turn op 1)]
        (is (= {:kind :rpc :reason :turn-result :transport :codex-app-server :rpc-code -32600} (:error r)))
        (is (= {:status :unknown} (get-in r [:identity :observed])))
        (is (= {:status :unknown} (get-in r [:identity :native-turn-id])))
        (is (not (str/includes? (pr-str r) secret))))
      (doseq [raw [nil {:status :completed :text nil} {:status secret :text secret}]]
        (let [p (doto (promise) (deliver raw))
              invalid (with-redefs [codex-turn/start! (fn [& _] {:result p})] (session/start-turn! h {:prompt "literal"}))
              e (turns/error #(session/await-turn invalid 1))]
          (is (= :contract (:kind e)))
          (is (< (count (pr-str e)) 180))
          (is (not (str/includes? (pr-str e) secret))))))))
