(ns clajent.session-work-test
  (:require [clojure.test :refer :all]
            [clojure.spec.alpha :as s]
            [clojure.data.json :as json]
            [clajent.work :as work]
            [clajent.managed-work :as example]
            [clajent.session-turn-test :as turns]
            [clajent.process-test :as fixture]
            [clojure.java.io :as io]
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

(deftest managed-preparation-preserves-literals-options-and-local-provenance
  (let [input {:raw " λ\n{\"literal\":false} "} calls (atom [])
        options {:provider-options {:summary nil :disabled-plugin-ids [] :output-schema nil}}
        spec {:id {:local :work} :input-check (fn [v] (swap! calls conj [:check v]) nil)
              :prompt (fn [v] (swap! calls conj [:render v]) (:raw v))}]
    (doseq [opts [{} {:provider-options {}}
                  (update options :provider-options dissoc :output-schema)]]
      (reset! calls [])
      (let [prepared (no-managed-effects (work/prepare-session spec input opts)) req (:request prepared)]
        (is (= {:local :work} (:work-id prepared)))
        (is (= (assoc opts :prompt (:raw input)) req))
        (is (identical? (:raw input) (:prompt req)))
        (is (= [:check :render] (mapv first @calls)))
        (is (every? #(identical? input (second %)) @calls))
        (is (= (contains? opts :provider-options) (contains? req :provider-options)))
        (when (contains? opts :provider-options)
          (is (identical? (:provider-options opts) (:provider-options req))))
        (is (not (contains? req :work-id)))
        (is (not (contains? req :metadata))))))
  (is (= {:work-id nil :request {:prompt "exact"}}
         (work/prepare-session {:prompt (constantly "exact")} {} {}))))

(deftest invalid-preparation-containers-and-structured-intent-precede-caller-functions
  (let [calls (atom 0) spec {:prompt (fn [_] (swap! calls inc) "exact")
                            :input-check (fn [_] (swap! calls inc) nil)}]
    (doseq [options [nil false [] (->Result nil nil) {:provider-options nil}
                     {:provider-options false} {:provider-options (->Result nil nil)}
                     {:provider :codex} {:cwd "/tmp"} {:prompt "caller"}
                     {:thread-id "caller"} {:output-schema nil} {:metadata {}}
                     {(Object.) (Object.)}]]
      (let [error (no-managed-effects (support/error #(work/prepare-session spec {} options)))]
        (is (= :invalid-input (:kind error)))
        (is (< (count (pr-str error)) 150))))
    (doseq [schema [nil false true {}]]
      (doseq [[definition options] [[(assoc spec :output {:json-schema schema}) {}]
                                  [spec {:provider-options {:output-schema schema}}]]]
        (is (= {:kind :invalid-request :stage :preparation
                :reason :structured-session-output-unsupported}
               (support/error #(work/prepare-session definition {} options))))))
    (is (zero? @calls))))

(deftest managed-input-and-render-errors-share-legacy-preparation-semantics
  (doseq [[checker expected] [[(constantly false) :input-rejected]
                             [(constantly {}) :input-rejected]
                             [(constantly (Object.)) :preparation-error]
                             [(fn [_] (throw (Exception. "input failed"))) :preparation-error]]]
    (let [renders (atom 0) spec {:input-check checker :prompt (fn [_] (swap! renders inc) "unused")}
          managed (support/failure #(work/prepare-session spec {} {}))
          legacy (support/failure #(work/prepare spec {} {:provider :claude :cwd "/tmp"}))]
      (is (= expected (:kind (second managed))))
      (is (= managed legacy))
      (is (zero? @renders))))
  (doseq [render [(constantly nil) (constantly false) (constantly " \n")
                  (fn [_] (throw (Exception. "render failed")))]]
    (let [spec {:prompt render} managed (support/failure #(work/prepare-session spec {} {}))]
      (is (= :preparation-error (:kind (second managed))))
      (is (= managed (support/failure #(work/prepare spec {} {:provider :claude :cwd "/tmp"}))))))
  ;; Existing one-shot validation owns its old domain; managed prompt authority rejects NUL.
  (is (= {:kind :invalid-input :path [:prompt] :reason :invalid-value}
         (support/error #(work/prepare-session {:prompt (constantly "x\u0000y")} {} {}))))
  (let [spec {:id :local :prompt (constantly "exact") :output {:json-schema false}}
        legacy (work/prepare spec {} {:provider :claude :cwd "/tmp"})]
    (is (contains? legacy :output-schema))
    (is (= false (:output-schema legacy)))
    (is (= {:work-id :local} (:metadata legacy)))))

(deftest preparation-leaves-provider-validation-and-admission-to-owned-turn-plan
  (doseq [provider [:claude :codex]]
    (support/with-session [h conn cwd provider {} false]
      (let [spec {:id :local :prompt (fn [input] (:literal input))}
            input {:literal " λ\n$(literal) "}
            prepared (no-managed-effects (work/prepare-session spec input {}))
            p (support/no-turn-effects (session/turn-plan h (:request prepared)))]
        (is (= :planned (:status p)))
        (is (identical? (:request prepared) (:request p)))
        (is (= provider (:provider p)))
        (is (= :local (:work-id prepared)))
        (let [options (case provider :claude {} :codex {:summary nil :disabled-plugin-ids []})
              prepared (no-managed-effects (work/prepare-session spec input {:provider-options options}))]
          (if (= provider :claude)
            (is (= :unsupported-provider-option
                   (:reason (support/error #(session/turn-plan h (:request prepared))))))
            (let [p (support/no-turn-effects (session/turn-plan h (:request prepared)))]
              (is (= :planned (:status p)))
              (is (= nil (get-in p [:native-options :params "summary"])))
              (is (= [] (get-in p [:native-options :params "disabledPluginIds"]))))))
        ;; Preparation preserves native invalid values; no duplicate option authority.
        (let [prepared (no-managed-effects
                         (work/prepare-session spec input {:provider-options {:model false}}))]
          (is (= false (get-in prepared [:request :provider-options :model])))
          (is (= :invalid-input (:kind (support/error #(session/turn-plan h (:request prepared)))))))))))

(deftest runnable-example-require-and-main-only-prepare-text
  (no-managed-effects
    (require 'clajent.managed-work :reload)
    (let [printed (with-out-str (example/-main))]
      (is (re-find #":work-id :example/literal-reply" printed))
      (is (re-find #"Reply exactly FOUR" printed))))
  (is (= :input-rejected
         (:kind (support/error #(work/prepare-session example/literal-work {:expected nil} {}))))))

(deftest composed-public-text-work-keeps-native-completion-separate-from-local-contract
  (doseq [provider [:claude :codex]]
    (let [failure (case provider :claude {"is_error" true "subtype" "error_during_execution"}
                                  :codex {"status" "failed" "omit_final" true})
          cases [{"text" ""} {"text" "WRONG"} {"text" " λ\nexact "} failure]]
      (support/with-session [h conn cwd provider {"managed" true "turn_cases" cases} false]
        (let [input {:expected " λ\nexact "}
              prepared (no-managed-effects (work/prepare-session example/literal-work input {}))
              planned (support/no-turn-effects (session/turn-plan h (:request prepared)))
              seen-results (atom [])]
          (is (identical? (:request prepared) (:request planned)))
          (doseq [[index native-status report-status stage]
                  [[0 :completed :rejected :output] [1 :completed :rejected :acceptance]
                   [2 :completed :accepted nil] [3 :failed :not-evaluated nil]]]
            ;; Each next start is an explicit caller choice, never a checker retry.
            (let [turn (session/start-turn! h (:request prepared))
                  r (session/await-turn turn 2000)
                  identity (:identity r) context (atom nil)
                  original-accept (:accept example/literal-work)
                  spec (assoc example/literal-work :accept
                              (fn [c] (reset! context c) (original-accept c)))
                  report (no-managed-effects (work/check-session spec input r))]
              (swap! seen-results conj r)
              (is (= native-status (:status r)))
              (is (= report-status (:status report)))
              (is (= (:work-id prepared) (:work-id report)))
              (is (= (inc index) (count (turns/inputs provider cwd))))
              (is (= (:connection-id @(:state conn)) (get-in r [:identity :observed :connection-id])))
              (is (= (if (= provider :claude) index nil) (get-in r [:identity :local-turn-index])))
              (if (= provider :codex)
                (is (= (str "turn-" (inc index)) (get-in r [:identity :native-turn-id :id])))
                (is (= :unknown (get-in r [:identity :native-turn-id :status]))))
              (when stage (is (= stage (:kind (last (:checks report))))))
              (if (contains? #{1 2} index)
                (do (is (identical? input (:input @context)))
                    (is (identical? r (:result @context)))
                    (is (identical? identity (get-in @context [:result :identity])))
                    (is (identical? (:answer r) (:value @context))))
                (is (nil? @context)))
              (when (= 2 index) (is (= (:expected input) (:answer r))))
              (is (true? (get-in (session/snapshot h) [:connection :alive?])))))
          (is (= [:completed :completed :completed :failed] (mapv :status @seen-results)))
          (is (every? #(= (get-in prepared [:request :prompt])
                         (case provider :claude (get-in % ["message" "content"])
                                        :codex (get-in % ["params" "input" 0 "text"])))
                      (turns/inputs provider cwd)))
          (let [closed (session/close! h)]
            (is (= :closed (:status closed)))
            (is (false? (get-in (session/snapshot h) [:connection :alive?])))
            (is (false? (fixture/fixture-alive? cwd)))))))))

(deftest composed-pending-work-is-not-evaluated-and-can-be-awaited-explicitly
  (doseq [provider [:claude :codex]]
    (support/with-session [h conn cwd provider {"managed" true "turn_cases" [{"mode" "gated" "text" "FOUR"}]} false]
      (let [prepared (work/prepare-session example/literal-work example/example-input {})
            turn (session/start-turn! h (:request prepared))
            _ (fixture/wait-file! cwd "turn-ready")
            pending (session/await-turn turn 1)
            report (no-managed-effects (work/check-session example/literal-work example/example-input pending))]
        (is (= :pending (:status pending)))
        (is (= :not-evaluated (:status report)))
        (is (= :execution-not-completed (:reason report)))
        (is (= 1 (count (turns/inputs provider cwd))))
        (is (true? (get-in (session/snapshot h) [:connection :alive?])))
        (spit (io/file cwd "turn-release") "")
        (let [r (session/await-turn turn 2000)]
          (is (= :completed (:status r)))
          (is (= :accepted (:status (no-managed-effects
                                     (work/check-session example/literal-work example/example-input r)))))
          (is (= 1 (count (turns/inputs provider cwd)))))))))
