(ns clajent.malli-example-test
  (:require [clojure.test :refer :all]
            [clajent.malli-example :as example]
            [clajent.work :as work]
            [clajent.internal.history-metadata :as history-metadata]
            [clajent.history-metadata-test :as history-metadata-fixtures]
            [clajent.internal.history-data :as history-data]
            [clajent.history-data-test :as history-data-fixtures]
            [clajent.internal.history-request :as history]
            [clajent.history-request-test :as history-fixtures]
            [clajent.internal.session-request :as session]
            [clajent.internal.session-data :as session-data]
            [clajent.session-data-test :as fact-fixtures]
            [clajent.internal.session-capabilities :as capability]
            [clajent.session-capabilities-test :as capability-fixtures]
            [clajent.internal.turn-request :as turn-request]
            [clajent.internal.structured-request :as structured]
            [clajent.structured-request-test :as structured-fixtures]
            [clajent.session-structured-result-test :as structured-results]
            [malli.core :as m]))

(def settings {:provider :claude :cwd "/tmp"})
(def valid-result {:status :completed :data {"revision" "abc" "answer" "Reviewed"}})

(deftest optional-malli-checkers-compose-with-existing-work-contracts
  (let [request (work/prepare example/work-definition {:revision "abc"} settings)]
    (is (= "Review revision abc" (:prompt request)))
    (is (= "object" (get-in request [:output-schema "type"])))
    (is (false? (get-in request [:output-schema "additionalProperties"])))
    (is (= #{"revision" "answer"} (set (get-in request [:output-schema "required"]))))
    (is (= :accepted (:status (work/check example/work-definition {:revision "abc"} valid-result))))))

(deftest closed-shapes-and-nil-reject-with-plain-diagnostics
  (doseq [value [{} {:revision nil} {:revision "abc" :extra true}]]
    (let [e (try (work/prepare example/work-definition value settings)
                 (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= :input-rejected (:kind e)))
      (is (seq (get-in e [:problems :problems])))))
  (doseq [value [{"revision" "abc"} {"revision" nil "answer" "x"}
                 {"revision" "abc" "answer" "x" "extra" true}]]
    (let [report (work/check example/work-definition {} (assoc valid-result :data value))]
      (is (= :rejected (:status report)))
      (is (= :output (get-in report [:checks 0 :kind])))
      (is (seq (get-in report [:checks 0 :problems :problems])))))
  (is (= :not-evaluated (:status (work/check example/work-definition {} {:status :failed})))))


(defrecord Opening [provider cwd])
(deftest managed-envelope-schema-parity-without-parallel-native-validation
  (let [validate (m/validator session/envelope-schema)
        check (example/checker session/envelope-schema)
        values [{:provider :claude :cwd "/does-not-have-to-exist/../literal"}
                {:provider :codex :cwd "/tmp" :provider-options {}}
                {:provider :codex :cwd "/tmp" :provider-options {:ephemeral false :config {"literal" nil}}}
                {:provider :claude :cwd "/tmp" :provider-options {:model nil}}
                {:provider :codex :cwd "/tmp" :initialization {:params {} :timeout-ms 1}}
                {:provider :claude :cwd "/tmp" :initialization {:params {} :timeout-ms Integer/MAX_VALUE}}
                {:provider :codex :cwd "/tmp" :initialization {:params {"clientInfo" {"name" "x" "version" "1"} "capabilities" nil} :timeout-ms 123}}
                {:provider :codex :cwd "/tmp" :initialization nil}
                {:provider :codex :cwd "/tmp" :initialization {}}
                {:provider :codex :cwd "/tmp" :initialization {:params {} :timeout-ms false}}
                {:provider :codex :cwd "/tmp" :initialization {:params nil :timeout-ms 1}}
                {:provider :codex :cwd "/tmp" :initialization {:params {} :timeout-ms 1 :extra false}}
                {:provider :claude :cwd "/tmp" :binary " ./missing --literal "}
                {:provider :codex :cwd "/tmp" :thread-timeout-ms 1}
                {:provider :codex :cwd "/tmp" :thread-timeout-ms Integer/MAX_VALUE :binary "~/literal"}
                {:provider :claude :cwd "/tmp" :thread-timeout-ms 1}
                {:provider :codex :cwd "/tmp" :thread-timeout-ms nil}
                {:provider :codex :cwd "/tmp" :thread-timeout-ms 0}
                {:provider :codex :cwd "/tmp" :thread-timeout-ms (inc (bigint Integer/MAX_VALUE))}
                {:provider :claude :cwd "/tmp" :binary nil}
                {:provider :claude :cwd "/tmp" :binary "\u0000"}
                {:provider :claude :cwd "/tmp" :binary "  "}
                nil {} (->Opening :claude "/tmp")
                {:provider "claude" :cwd "/tmp"} {:provider :claude :cwd "relative"}
                {:provider :claude :cwd "/a\u0000b"} {:provider :claude :cwd "/tmp" :provider-options nil}
                {:provider :claude :cwd "/tmp" :prompt "unknown-opening-key"}]]
    (doseq [value values]
      (let [valid? (try (session/validate-envelope! value) true (catch clojure.lang.ExceptionInfo _ false))
            problems (check value)]
        (is (= valid? (validate value)))
        (is (= valid? (nil? problems)))
        (when problems
          (is (not (contains? problems :value)))
          (is (every? #(not (contains? % :schema)) (:problems problems))))))
    ;; Shape allows a plain map; existing native authority rejects its model semantics.
    (is (true? (validate {:provider :claude :cwd "/tmp" :provider-options {:model nil}})))
    (is (= [:provider-options :model]
           (try (session/plan {:provider :claude :cwd "/tmp" :provider-options {:model nil}})
                (catch clojure.lang.ExceptionInfo e (:path (ex-data e))))))))

(deftest plain-session-fact-schema-and-explainer-parity
  (doseq [[spec value expected?] fact-fixtures/cases]
    (let [validate (m/validator (:schema spec))
          check (example/checker (:schema spec))
          problems (check value)]
      (is (= expected? (nil? ((session-data/checker spec) value))))
      (is (= expected? (validate value)))
      (is (= expected? (nil? problems)))
      (when problems
        (is (every? #(not (contains? % :schema)) (:problems problems)))
        (is (not (contains? problems :value)))))))

(deftest managed-turn-envelope-shape-and-native-semantics-stay-separate
  (let [validate (m/validator turn-request/envelope-schema)
        check (example/checker turn-request/envelope-schema)
        values [{:prompt "λ\n$(literal)"} {:prompt "literal" :provider-options {}}
                {:prompt "literal" :provider-options {:output-schema false :permissions nil}}
                {:prompt "literal" :provider-options {:future "shape-only"}}
                nil {} (->Opening :claude "/tmp")
                {:prompt nil} {:prompt false} {:prompt "  "} {:prompt "x\u0000y"}
                {:prompt "literal" :provider-options nil} {:prompt "literal" :provider-options []}
                {:prompt "literal" :provider-options (->Opening :claude "/tmp")}
                {:prompt "literal" :thread-id "caller"} {:prompt "literal" :provider :codex}
                {:prompt "literal" :input []}]]
    (doseq [value values]
      (let [valid? (try (turn-request/validate-envelope! value) true (catch clojure.lang.ExceptionInfo _ false))
            problems (check value)]
        (is (= valid? (validate value)))
        (is (= valid? (nil? problems)))
        (when problems
          (is (not (contains? problems :value)))
          (is (every? #(not (contains? % :schema)) (:problems problems))))))
    (is (validate {:prompt "literal" :provider-options {}}))
    (is (= :unsupported-provider-option
           (try (turn-request/native-plan :claude nil {:prompt "literal" :provider-options {}})
                (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))))

(deftest implemented-client-capability-shape-parity
  (let [validate (m/validator capability/schema)
        check (example/checker capability/schema)]
    (doseq [[value valid?] capability-fixtures/cases]
      (is (= valid? (validate value)))
      (is (= valid? (nil? (capability/check value))))
      (is (= valid? (nil? (check value)))))))

(deftest structured-schema-intent-shape-and-explainer-parity
  (let [validate (m/validator structured/schema)
        check (example/checker structured/schema)]
    (doseq [[intent valid?] structured-fixtures/cases]
      (let [problems (check intent)]
        (is (= valid? (validate intent)))
        (is (= valid? (nil? (structured/check intent))))
        (is (= valid? (nil? problems)))
        (when problems
          (is (not (contains? problems :value)))
          (is (every? #(not (contains? % :schema)) (:problems problems))))))))

(deftest structured-result-report-shape-and-explainer-parity
  (let [spec session-data/structured-turn-result validate (m/validator (:schema spec))
        check (example/checker (:schema spec))]
    (doseq [[value valid?] structured-results/cases]
      (let [problems (check value)]
        (is (= valid? (validate value)))
        (is (= valid? (nil? ((session-data/checker spec) value))))
        (is (= valid? (nil? problems)))
        (when problems
          (is (not (contains? problems :value)))
          (is (every? #(not (contains? % :schema)) (:problems problems))))))))

(defn -main [& _]
  (let [r (run-tests 'clajent.malli-example-test)]
    (shutdown-agents)
    (when (pos? (+ (:fail r) (:error r))) (System/exit 1))))


(deftest historical-request-shape-and-explicit-budget-parity
  (let [validate (m/validator history/schema)
        explain (example/checker history/schema)]
    (doseq [[value valid?] history-fixtures/cases]
      (is (= valid? (validate value)))
      (is (= valid? (nil? (history/check value))))
      (is (= valid? (nil? (explain value))))
      (when-not valid?
        (is (seq (:problems (explain value))))))
    ;; Cross-field budget validation rejects before any filename interpretation.
    (let [value (assoc history-fixtures/request :files ["/a.jsonl" "/b.jsonl"]
                       :limits {:max-files 1})]
      (is (false? (validate value)))
      (is (= :budget-exceeded (get-in (history/check value) [:problems 0 :reason]))))))


(deftest supplied-historical-report-single-authority-parity
  (let [validate (m/validator history-data/schema)
        explain (example/checker history-data/schema)]
    (doseq [[value valid?] history-data-fixtures/cases]
      (is (= valid? (validate value)))
      (is (= valid? (nil? (history-data/check value))))
      (is (= valid? (nil? (explain value))))
      (when-not valid?
        (is (seq (:problems (explain value))))
        (is (not (contains? (explain value) :value)))))))


(deftest metadata-reader-outcome-shape-parity
  (let [validate (m/validator history-metadata/schema)
        explain (example/checker history-metadata/schema)]
    (doseq [[value valid?] history-metadata-fixtures/cases]
      (is (= valid? (validate value)))
      (is (= valid? (nil? (history-metadata/check value))))
      (is (= valid? (nil? (explain value))))
      (when-not valid?
        (is (seq (:problems (explain value))))
        (is (not (contains? (explain value) :value)))))))
