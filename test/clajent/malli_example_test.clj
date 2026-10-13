(ns clajent.malli-example-test
  (:require [clojure.test :refer :all]
            [clajent.malli-example :as example]
            [clajent.work :as work]))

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

(defn -main [& _]
  (let [r (run-tests 'clajent.malli-example-test)]
    (shutdown-agents)
    (when (pos? (+ (:fail r) (:error r))) (System/exit 1))))
