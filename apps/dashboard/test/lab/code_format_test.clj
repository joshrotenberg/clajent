(ns lab.code-format-test
  (:require [clojure.test :refer [deftest is testing]]
            [lab.code-format :as code-format]))

(deftest completed-calls-show-recorded-milliseconds
  (doseq [[call expected]
          [[{:role :worker :provider :codex :status :completed :duration-ms 1234}
            "worker · codex · completed · duration 1234 ms"]
           [{:role :review :provider :claude :status :completed :duration-ms 60001}
            "review · claude · completed · duration 60001 ms"]
           [{:role :worker :provider :claude :status :completed :duration-ms 0}
            "worker · claude · completed · duration 0 ms"]
           [{:role :review :provider :codex :status :completed :duration-ms 0}
            "review · codex · completed · duration 0 ms"]]]
    (is (= expected (code-format/call-label call)))))

(deftest completed-calls-without-recorded-duration-are-unknown
  (doseq [[call expected]
          [[{:role :worker :provider :codex :status :completed}
            "worker · codex · completed · duration unknown"]
           [{:role :review :provider :claude :status :completed}
            "review · claude · completed · duration unknown"]]]
    (testing "Absent duration"
      (is (= expected (code-format/call-label call))))
    (testing "Explicit nil duration"
      (is (= expected (code-format/call-label (assoc call :duration-ms nil)))))))

(deftest other-call-statuses-keep-the-existing-label
  (doseq [[call expected]
          [[{:role :worker :provider :claude :status :admitted}
            "worker · claude · admitted"]
           [{:role :review :provider :codex :status :admitted}
            "review · codex · admitted"]
           [{:role :worker :provider :codex :status :pending}
            "worker · codex · pending"]
           [{:role :review :provider :claude :status :failed}
            "review · claude · failed"]
           [{:role :worker :provider :codex :status :interrupted}
            "worker · codex · interrupted"]]
          duration-fields [{} {:duration-ms nil} {:duration-ms 0} {:duration-ms 1234}]]
    (is (= expected (code-format/call-label (merge call duration-fields))))))
