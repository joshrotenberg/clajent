(ns clajent.session-work-test
  (:require [clojure.test :refer :all]
            [clojure.spec.alpha :as s]
            [clojure.data.json :as json]
            [clajent.work :as work]
            [clajent.session :as session]
            [clajent.core :as core]
            [clajent.turn-request-test :as support]))

(defn result [provider answer]
  {:provider provider :transport (case provider :claude :claude-duplex :codex :codex-app-server)
   :status :completed :answer answer :partial-text "preview is not answer" :error nil
   :identity {:observed {:status :unknown} :native-turn-id {:status :unknown}
              :local-turn-index (when (= provider :claude) 0)}})
(defrecord Result [status answer])
(def definition {:id :text/example :prompt (constantly "unused")})
(defmacro no-managed-effects [& body]
  `(support/no-turn-effects
     (with-redefs [session/open! (fn [& _#] (throw (AssertionError. "No launch")))
                   session/start-turn! (fn [& _#] (throw (AssertionError. "No turn")))
                   session/await-turn (fn [& _#] (throw (AssertionError. "No wait")))
                   session/next-observation! (fn [& _#] (throw (AssertionError. "No poll")))
                   session/interrupt! (fn [& _#] (throw (AssertionError. "No control")))
                   core/start! (fn [& _#] (throw (AssertionError. "No one-shot")))
                   json/read-str (fn [& _#] (throw (AssertionError. "No JSON parse")))] ~@body)))

(deftest exact-answer-original-input-and-result-reach-checkers-without-conversion
  (doseq [provider [:claude :codex]]
    (let [answer " \n{\"looks\":\"JSON\"}\u0000λ " input {:revision "exact"} r (result provider answer)
          calls (atom [])
          spec (assoc definition
                      :prompt (fn [_] (throw (AssertionError. "No render")))
                      :input-check (fn [_] (throw (AssertionError. "No prepare/input check")))
                      :output {:check (fn [value] (swap! calls conj [:output value]) nil)}
                      :accept (fn [context] (swap! calls conj [:accept context]) nil))
          report (no-managed-effects (work/check-session spec input r)) context (second (second @calls))]
      (is (= :accepted (:status report)))
      (is (= [:output :acceptance] (mapv :kind (:checks report))))
      (is (identical? answer (second (first @calls))))
      (is (identical? input (:input context)))
      (is (identical? r (:result context)))
      (is (identical? answer (:value context)))
      (is (= :completed (:status r)))
      (is (= answer (:answer r)))
      (is (not (contains? r :text)))
      (is (not (contains? report :answer)))
      (is (not (contains? report :result))))))

(deftest noncompleted-and-no-checks-never-promote-partial-or-receipt
  (let [calls (atom 0) checker (fn [_] (swap! calls inc) nil)
        spec (assoc definition :output {:check checker :json-schema false} :accept checker)]
    (doseq [r [(assoc (result :claude "x") :status :failed :answer nil)
               (assoc (result :codex "x") :status :interrupted :answer nil)
               (assoc (result :codex "x") :status :closed :answer nil)
               {:provider :claude :transport :claude-duplex :status :pending :wait-status :expired}]]
      (is (= {:work-id :text/example :checks [] :status :not-evaluated :reason :execution-not-completed}
             (no-managed-effects (work/check-session spec {} r)))))
    (is (zero? @calls)))
  (is (= {:work-id :text/example :checks [] :status :not-evaluated :reason :no-checks}
         (work/check-session definition {} (result :codex "")))))

(deftest nil-pass-output-short-circuit-and-checker-errors-share-existing-work-semantics
  (doseq [problem [false [] {} #{:rejected} '(expected text)]]
    (let [accepts (atom 0) spec (assoc definition :output {:check (constantly problem)}
                                    :accept (fn [_] (swap! accepts inc) nil))
          r (result :claude "answer") report (work/check-session spec {} r)]
      (is (= :rejected (:status report)))
      (is (= problem (get-in report [:checks 0 :problems])))
      (is (= 1 (count (:checks report))))
      (is (zero? @accepts))
      (is (= :completed (:status r)))))
  (doseq [stage [:output :acceptance]
          [checker expected] [[(fn [_] (throw (Exception. "checker failed"))) :checker-exception]
                              [(constantly (Object.)) :invalid-checker-return]
                              [(constantly (repeat :forever)) :invalid-checker-return]]]
    (let [spec (if (= stage :output) (assoc definition :output {:check checker}) (assoc definition :accept checker))
          report (work/check-session spec {} (result :codex "answer"))]
      (is (= :error (:status report)))
      (is (= stage (:stage report)))
      (is (= expected (get-in report [:error :kind])))))
  (let [spec (assoc definition :output {:check (fn [v] (when-not (= "answer" v) {:bad :text}))}
                              :accept (fn [{:keys [value]}] (when-not (= "answer" value) {:bad :acceptance})))
        old {:status :completed :text "answer"} managed (result :claude "answer")]
    (is (= (work/check spec {} old) (work/check-session spec {} managed))))
  (let [spec (assoc definition :accept (constantly {:revision :mismatch}))]
    (is (= :rejected (:status (work/check-session spec {} (result :codex "answer")))))))

(deftest malformed-and-structured-results-reject-before-caller-code
  (let [calls (atom 0) spec (assoc definition :output {:check (fn [_] (swap! calls inc) nil)})
        r (result :codex "answer") secret (apply str (repeat 2000 "private"))]
    (doseq [invalid [nil {} (->Result :completed "answer") {:status :completed :text "old"}
                     (assoc r :answer nil) (assoc r :answer (Object.))
                     (assoc r :native {:resource (Object.)})
                     (assoc r :identity (->Result :completed "id"))
                     (assoc r secret (Object.))
                     {:provider :codex :transport :codex-app-server :action :interrupt
                      :status :pending :wait-status :expired}
                     (-> r (dissoc :answer :partial-text) (assoc :status :acknowledged :action :interrupt))]]
      (let [error (no-managed-effects (support/error #(work/check-session spec {} invalid)))]
        (is (= :contract (:kind error)))
        (is (vector? (:path error)))
        (is (< (count (pr-str error)) 180))))
    (is (zero? @calls))
    (doseq [schema [nil false true {} {"type" "object"}]]
      (is (= {:kind :invalid-request :stage :check :reason :structured-session-output-unsupported}
             (support/error #(work/check-session (assoc-in spec [:output :json-schema] schema) {} r)))))
    (is (zero? @calls))))

(s/def ::text #(= "exact" %))
(deftest spec-compatible-checkers-need-no-production-schema-dependency
  (let [spec (assoc definition :output {:check (partial s/explain-data ::text)})]
    (is (= :accepted (:status (work/check-session spec {} (result :claude "exact")))))
    (let [report (work/check-session spec {} (result :claude " wrong "))]
      (is (= :rejected (:status report)))
      (is (seq (get-in report [:checks 0 :problems ::s/problems]))))))

(deftest actual-public-managed-results-check-without-native-effects-or-relabeling
  (doseq [provider [:claude :codex]]
    (let [failure (case provider :claude {"is_error" true "subtype" "error_during_execution"}
                                  :codex {"status" "failed" "omit_final" true})]
      (support/with-session [h conn cwd provider {"managed" true "turn_cases" [{"text" " exact "} failure]} false]
        (let [r (session/await-turn (session/start-turn! h {:prompt "literal"}) 2000)
              identity (:identity r) context (atom nil)
              spec (assoc definition :output {:check #(when-not (= " exact " %) {:wrong :text})}
                          :accept (fn [value] (reset! context value) nil))
              report (no-managed-effects (work/check-session spec {} r))]
          (is (= :accepted (:status report)))
          (is (identical? r (:result @context)))
          (is (identical? identity (get-in @context [:result :identity])))
          (is (= " exact " (:value @context)))
          (let [failed (session/await-turn (session/start-turn! h {:prompt "native failure"}) 2000)
                report (no-managed-effects (work/check-session spec {} failed))]
            (is (= :failed (:status failed)))
            (is (= :not-evaluated (:status report)))
            (is (= :execution-not-completed (:reason report)))
            (is (identical? r (:result @context)))))))))
