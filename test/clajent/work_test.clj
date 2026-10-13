(ns clajent.work-test
  (:require [clajent.work :as work]
            [clojure.edn :as edn]
            [clojure.spec.alpha :as s]
            [clojure.test :refer [deftest is testing]]))

(def settings {:provider :claude :cwd "/does-not-have-to-exist-for-prepare"
               :provider-options {:tools [] :permission-mode "dontAsk"}})
(def schema {"type" "object" "properties" {"revision" {"type" "string"}}
             "required" ["revision"] "additionalProperties" false})
(def definition
  {:id :review/example
   :input-check (fn [input] (when-not (string? (:revision input)) {:revision :expected-string}))
   :prompt (fn [input] (str "Review " (:revision input)))
   :output {:json-schema schema
            :check (fn [value]
                     (when-not (and (map? value) (string? (get value "revision")))
                       {:shape :invalid}))}
   :accept (fn [{:keys [input value]}]
             (when-not (= (:revision input) (get value "revision"))
               {:revision :mismatch}))})

(defn exception-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (ex-data error))))

(defn roundtrip [value] (edn/read-string (pr-str value)))

(deftest prepare-renders-data-without-filesystem-or-process
  (let [input {:revision "HEAD~1\nλ"}
        request (work/prepare definition input (assoc settings :metadata {:caller :demo}))]
    (is (= "Review HEAD~1\nλ" (:prompt request)))
    (is (= schema (:output-schema request)))
    (is (= (:provider-options settings) (:provider-options request)))
    (is (= {:caller :demo :work-id :review/example} (:metadata request)))
    (is (= request (roundtrip request)))))

(deftest prepare-rejects-input-before-rendering
  (let [rendered (atom 0)
        spec (assoc definition :prompt (fn [_] (swap! rendered inc) "never"))
        error (exception-data #(work/prepare spec {} settings))]
    (is (= :input-rejected (:kind error)))
    (is (= :input (:stage error)))
    (is (= {:revision :expected-string} (:problems error)))
    (is (zero? @rendered))))

(deftest nonnil-is-rejection-even-when-false-or-empty
  (doseq [problems [false [] {} #{:bad} '(expected string?)]]
    (let [spec (assoc definition :input-check (constantly problems))
          error (exception-data #(work/prepare spec {} settings))]
      (is (= :input-rejected (:kind error)))
      (is (= problems (:problems error))))))

(deftest input-checker-exception-and-malformed-return-are-errors
  (doseq [[checker expected] [[(fn [_] (throw (ex-info "checker failed" {:details :not-serialized})))
                             :checker-exception]
                            [(fn [_] (assert false "input assertion failed")) :checker-exception]
                            [(constantly (Object.)) :invalid-checker-return]
                            [(constantly identity) :invalid-checker-return]]]
    (let [error (exception-data #(work/prepare (assoc definition :input-check checker) {} settings))]
      (is (= :preparation-error (:kind error)))
      (is (= :input (:stage error)))
      (is (= expected (get-in error [:error :kind])))
      (is (= error (roundtrip error))))))

(deftest render-failures-are-explicit
  (doseq [[render expected] [[(fn [_] (throw (IllegalStateException. "bad render"))) :prompt-exception]
                            [(fn [_] (assert false "render assertion failed")) :prompt-exception]
                            [(constantly "  \n") :invalid-prompt]
                            [(constantly nil) :invalid-prompt]
                            [(constantly {:prompt "not a string"}) :invalid-prompt]]]
    (let [error (exception-data #(work/prepare (assoc definition :prompt render)
                                             {:revision "a"} settings))]
      (is (= :prompt (:stage error)))
      (is (= expected (get-in error [:error :kind]))))))

(deftest explicit-work-and-request-conflicts
  (doseq [opts [(assoc settings :prompt "already rendered")
                (assoc settings :output-schema schema)
                (assoc settings :metadata {:work-id :other})
                (assoc settings :metadata nil)
                (assoc settings :on-event identity)
                (assoc settings :provider-options {:tools [] :wrong true})
                (assoc settings :session {:provider :codex :id "wrong-provider"})]]
    (is (some? (exception-data #(work/prepare definition {:revision "a"} opts)))))
  (doseq [spec [(assoc definition :unknown true)
                (assoc definition :prompt :revision)
                (assoc definition :accept {})
                (assoc definition :output {:check identity :extra true})]]
    (is (= :invalid-work (:kind (exception-data #(work/prepare spec {:revision "a"} settings)))))))

(deftest output-check-precedes-acceptance
  (let [calls (atom [])
        spec (assoc definition
                    :output {:json-schema schema
                             :check (fn [value] (swap! calls conj [:output value]) {:shape :invalid})}
                    :accept (fn [_] (swap! calls conj :acceptance)))
        result {:status :completed :text "native final" :data {"wrong" 1}}
        report (work/check spec {:revision "a"} result)]
    (is (= :rejected (:status report)))
    (is (= [[:output {"wrong" 1}]] @calls))
    (is (= [{:kind :output :status :rejected :problems {:shape :invalid}}] (:checks report)))
    (is (= :completed (:status result)))
    (is (= report (roundtrip report)))))

(deftest acceptance-rejects-correspondence-after-valid-shape
  (let [report (work/check definition {:revision "a"}
                           {:status :completed :data {"revision" "b"}})]
    (is (= :rejected (:status report)))
    (is (= [:passed :rejected] (mapv :status (:checks report))))
    (is (= {:revision :mismatch} (get-in report [:checks 1 :problems])))))

(deftest acceptance-receives-exact-input-result-and-value
  (let [observed (atom nil)
        spec (assoc definition :accept (fn [context] (reset! observed context) nil))
        input {:revision "a"}
        result {:status :completed :data {"revision" "a"} :native {"proof" "none"}}
        report (work/check spec input result)]
    (is (= :accepted (:status report)))
    (is (= {:input input :result result :value (:data result)} @observed))
    (is (= [:output :acceptance] (mapv :kind (:checks report))))))

(deftest failed-execution-skips-all-checks
  (let [spec (assoc definition :accept (fn [_] (throw (Exception. "must not run")))
                   :output {:json-schema schema :check (fn [_] (throw (Exception. "must not run")))})]
    (doseq [status [:failed :timed-out :cancelled :running]]
      (is (= {:work-id :review/example :status :not-evaluated
              :reason :execution-not-completed :checks []}
             (work/check spec {} {:status status}))))))

(deftest missing-structured-output-versus-explicit-json-null
  (let [seen (atom ::unseen)
        spec {:prompt (constantly "x")
              :output {:json-schema {"type" "null"}
                       :check (fn [value] (reset! seen value) nil)}}
        missing (work/check spec {} {:status :completed :text "null"})
        present (work/check spec {} {:status :completed :text "null" :data nil})]
    (is (= :rejected (:status missing)))
    (is (= :missing-structured-output (get-in missing [:checks 0 :problems :reason])))
    (is (= :accepted (:status present)))
    (is (nil? @seen))
    (is (not (contains? (roundtrip {:status :completed}) :data)))
    (is (contains? (roundtrip {:status :completed :data nil}) :data))))

(deftest text-output-and-no-checks
  (let [observed (atom nil)
        spec {:prompt (constantly "x") :output {:check (fn [text] (reset! observed text) nil)}}]
    (is (= :accepted (:status (work/check spec {} {:status :completed :text "answer" :data "irrelevant"}))))
    (is (= "answer" @observed)))
  (doseq [spec [{:prompt (constantly "x")}
                {:prompt (constantly "x") :output {:json-schema {"type" "null"}}}]]
    (is (= {:work-id nil :status :not-evaluated :reason :no-checks :checks []}
           (work/check spec {} {:status :completed :text "null" :data nil}))))
  (is (= :rejected (:status (work/check {:prompt (constantly "x")
                                       :output {:json-schema {"type" "null"}}}
                                      {} {:status :completed})))))

(deftest local-check-failure-is-separate-from-rejection
  (doseq [[checker expected] [[(fn [_] (throw (Exception. "verification unavailable"))) :checker-exception]
                            [(fn [_] (assert false "contract assertion failed")) :checker-exception]
                            [(constantly (Object.)) :invalid-checker-return]
                            [(constantly (repeat :forever)) :invalid-checker-return]]]
    (doseq [stage [:output :acceptance]]
      (let [spec (if (= stage :output)
                   {:prompt (constantly "x") :output {:check checker}}
                   {:prompt (constantly "x") :accept checker})
            report (work/check spec {} {:status :completed :text "x"})]
        (is (= :error (:status report)))
        (is (= stage (:stage report)))
        (is (= expected (get-in report [:error :kind])))
        (is (= report (roundtrip report)))))))

(s/def ::revision string?)
(s/def ::review-input (s/keys :req-un [::revision]))

(deftest spec-alpha-is-an-ordinary-checker
  (let [spec {:prompt pr-str :input-check (partial s/explain-data ::review-input)}
        error (exception-data #(work/prepare spec {:revision 42} settings))]
    (is (= :input-rejected (:kind error)))
    (is (seq (:clojure.spec.alpha/problems (:problems error))))
    (is (= error (roundtrip error)))
    (is (= "{:revision \"a\"}"
           (:prompt (work/prepare spec {:revision "a"} settings))))))

(deftest captured-definition-retains-original-contract
  (let [definition-var (atom definition)
        captured @definition-var
        input {:revision "a"}
        request (work/prepare captured input settings)]
    (reset! definition-var (assoc definition :accept (constantly {:new :contract})))
    (is (= "Review a" (:prompt request)))
    (is (= :accepted (:status (work/check captured input {:status :completed :data {"revision" "a"}}))))))
