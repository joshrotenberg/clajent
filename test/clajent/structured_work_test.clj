(ns clajent.structured-work-test
  (:require [clojure.test :refer :all]
            [clojure.spec.alpha :as s]
            [clajent.work :as work]
            [clajent.session :as session]
            [clajent.session-work-test :as text]
            [clajent.session-structured-result-test :as structured]
            [clajent.turn-request-test :as support]
            [clajent.session-turn-test :as turns]
            [clajent.process-test :as fixture]))

(def definition {:id :structured/example :prompt (fn [_] (throw (AssertionError. "No rendering")))
                 :input-check (fn [_] (throw (AssertionError. "No input check")))})
(defn result [provider value]
  (assoc structured/settled :provider provider
         :transport (case provider :claude :claude-duplex :codex :codex-app-server)
         :format (structured/format-for provider) :output {:status :decoded :data value}))
(defmacro no-effects [& body]
  `(text/no-managed-effects
     (with-redefs [session/await-structured-turn (fn [& _#] (throw (AssertionError. "No structured wait")))]
       ~@body)))
(defrecord Result [status output])

(deftest decoded-values-and-original-context-reach-shared-checkers-exactly
  (doseq [provider [:claude :codex]
          value [nil false true 7 1.25M "" " {\"looks\":true} \u0000λ " [] {} [nil false {"λ" "\n"}]]]
    (let [r (result provider value) input {:original false} calls (atom [])
          ;; false schema would reject every value under a generic validator.
          ;; Here it is intent only; caller checking remains the explicit authority.
          spec (assoc definition :output {:json-schema false :check (fn [v] (swap! calls conj [:output v]) nil)}
                      :accept (fn [ctx] (swap! calls conj [:accept ctx]) nil))
          report (no-effects (work/check-structured-session spec input r)) ctx (second (second @calls))]
      (is (= :accepted (:status report)))
      (is (= [:output :acceptance] (mapv :kind (:checks report))))
      (is (identical? value (second (first @calls))))
      (is (identical? value (:value ctx)))
      (is (identical? input (:input ctx)))
      (is (identical? r (:result ctx)))
      (is (= :completed (get-in r [:root :status])))
      (is (= {:status :decoded :data value} (:output r)))
      (is (= #{:work-id :status :checks} (set (keys report)))))))

(deftest pending-noncompleted-local-errors-and-no-checks-skip-callbacks
  (let [calls (atom 0) checker (fn [_] (swap! calls inc) nil)
        spec (assoc definition :output {:check checker} :accept checker)]
    (doseq [provider [:claude :codex]]
      (let [r (result provider nil)
            pending {:provider provider :transport (:transport r) :format (:format r)
                     :status :pending :wait-status :expired}]
        (doseq [root [:failed :interrupted :closed]]
          (let [x (-> r (assoc-in [:root :status] root)
                      (assoc :output {:status :not-evaluated :reason :root-not-completed}))]
            (is (= {:work-id :structured/example :checks [] :status :not-evaluated
                    :reason :execution-not-completed}
                   (no-effects (work/check-structured-session spec {} x))))))
        (is (= :execution-not-completed
               (:reason (no-effects (work/check-structured-session spec {} pending)))))
      (is (= {:work-id :structured/example :checks [] :status :not-evaluated
              :reason :structured-output-not-decoded}
             (no-effects (work/check-structured-session spec {}
                         (assoc (result provider nil) :output {:status :error :reason :invalid-json-document}))))))
    (is (zero? @calls)))
  (is (= {:work-id :structured/example :checks [] :status :not-evaluated :reason :no-checks}
         (work/check-structured-session definition {} (result :claude nil))))))

(deftest shared-nil-pass-order-rejection-and-bounded-checker-errors
  (doseq [problem [false [] {} #{:bad} '(expected output)]]
    (let [calls (atom 0) spec (assoc definition :output {:check (constantly problem)}
                                   :accept (fn [_] (swap! calls inc) nil))
          report (work/check-structured-session spec {} (result :codex false))]
      (is (= :rejected (:status report)))
      (is (= problem (get-in report [:checks 0 :problems])))
      (is (= 1 (count (:checks report))))
      (is (zero? @calls))))
  (doseq [stage [:output :acceptance]
          [checker kind] [[(fn [_] (throw (ex-info (apply str (repeat 10000 "private")) {:resource (Object.)}))) :checker-exception]
                          [(constantly (Object.)) :invalid-checker-return]
                          [(constantly (repeat :infinite)) :invalid-checker-return]]]
    (let [spec (if (= stage :output) (assoc definition :output {:check checker}) (assoc definition :accept checker))
          r (result :codex false) report (work/check-structured-session spec {} r)]
      (is (= :error (:status report)))
      (is (= stage (:stage report)))
      (is (= kind (get-in report [:error :kind])))
      (is (< (count (pr-str report)) 700))
      (is (not (re-find #"private|resource" (pr-str report))))
      (is (= :completed (get-in r [:root :status])))))
  (let [spec (assoc definition :accept (constantly false))]
    (is (= :rejected (:status (work/check-structured-session spec {} (result :claude nil)))))))

(deftest shared-shape-and-schema-intent-reject-before-callbacks
  (let [calls (atom 0) spec (assoc definition :output {:check (fn [_] (swap! calls inc) nil)})
        r (result :codex false) secret (apply str (repeat 2000 "private"))]
    (doseq [invalid [nil {} (->Result :settled {}) (assoc r secret (Object.))
                     (assoc r :native {:resource (Object.)}) (assoc-in r [:output :data] (Object.))
                     (update r :output dissoc :data) (assoc-in r [:root :status] :failed)
                     (text/result :codex "false") {:status :acknowledged :action :interrupt}]]
      (let [error (no-effects (support/error #(work/check-structured-session spec {} invalid)))]
        (is (= :contract (:kind error)))
        (is (< (count (pr-str error)) 180))))
    (doseq [schema [nil "preencoded" [] {:type "object"} (Object.) ##Inf]]
      (is (= {:kind :invalid-work :stage :check :key :output/json-schema :reason :invalid-value}
             (no-effects (support/error #(work/check-structured-session (assoc-in spec [:output :json-schema] schema) {} r))))))
    (doseq [schema [false true {} {"type" "boolean"}]]
      (is (= :accepted (:status (work/check-structured-session (assoc-in spec [:output :json-schema] schema) {} r)))))
    (is (= 4 @calls))))

(s/def ::flag boolean?)
(deftest spec-and-legacy-work-checking-remain-compatible
  (let [spec (assoc definition :output {:json-schema false :check (partial s/explain-data ::flag)})]
    (is (= :accepted (:status (work/check-structured-session spec {} (result :codex false)))))
    (is (= :rejected (:status (work/check-structured-session spec {} (result :codex 7))))))
  (doseq [value [nil false 7 [] {}]]
    (let [spec (assoc definition :output {:json-schema true :check (constantly nil)} :accept (constantly nil))]
      (is (= (work/check spec {} {:status :completed :data value})
             (work/check-structured-session spec {} (result :claude value))))))
  (let [spec (assoc definition :output {:check (constantly nil)})]
    (is (= (work/check spec {} {:status :completed :text " exact "})
           (work/check-session spec {} (text/result :codex " exact ")))))
  (is (= :structured-session-output-unsupported
         (:reason (support/error #(work/check-session (assoc definition :output {:json-schema false}) {}
                                                     (text/result :codex "false")))))))

(deftest actual-public-structured-roots-and-local-rejection-remain-separate
  (doseq [provider [:claude :codex]]
    (structured/with-session [h conn cwd provider
                              {"managed" true "turn_cases"
                               [(case provider :claude {"omit_result" true "structured_output" false}
                                               :codex {"text" "false"})]} true]
      (let [turn (session/start-turn! h (structured/request provider true))
            r (session/await-structured-turn turn (structured/format-for provider) 2000)
            ctx (atom nil) spec (assoc definition :accept (fn [c] (reset! ctx c) nil))
            accepted (no-effects (work/check-structured-session spec {} r))
            rejected (no-effects (work/check-structured-session (assoc spec :output {:check (constantly false)}) {} r))]
        (is (= :accepted (:status accepted)))
        (is (= :rejected (:status rejected)))
        (is (identical? r (:result @ctx)))
        (is (false? (:value @ctx)))
        (is (= :completed (get-in r [:root :status])))
        (is (= 1 (count (turns/inputs provider cwd))))
        (is (= :closed (:status (session/close! h))))
        (is (false? (fixture/fixture-alive? cwd)))))))
