(ns clajent.public-api-example-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clojure.edn :as edn]
            [clajent.public-api :as example]
            [clajent.claude :as claude]
            [clajent.codex :as codex]
            [clajent.core :as core]
            [clajent.session :as session]
            [clajent.process-test :as fixture]
            [clajent.session-test :as opening]
            [clajent.session-turn-test :as turns]))

(deftest canonical-main-plans-only-and-retains-both-provider-option-boundaries
  (with-redefs [claude/query! (fn [& _] (throw (AssertionError. "No native call")))
                codex/exec! (fn [& _] (throw (AssertionError. "No native call")))
                core/start! (fn [& _] (throw (AssertionError. "No invocation")))
                session/open! (fn [& _] (throw (AssertionError. "No opening")))]
    (is (re-find #"Plan only" (with-out-str (example/-main))))
    (fixture/with-fixture [cwd {}]
      (let [printed (edn/read-string (with-out-str (example/-main cwd)))]
        (is (= #{:claude :codex} (set (keys printed))))
        (doseq [provider [:claude :codex]]
          (let [request (example/one-shot-request provider cwd)
                native (example/native-options provider cwd)
                view (get printed provider)]
            (is (= native (:native-options view)))
            (is (= (merge (dissoc request :provider :provider-options) (:provider-options request)) native))
            (is (= example/prompt (:stdin (:one-shot-plan view))))
            (is (= :planned (get-in view [:session-plan :status])))
            (is (= cwd (get-in view [:session-plan :process :cwd])))))
        (is (not (.exists (io/file cwd "pid"))))
        (is (not (.exists (io/file cwd "seen.json"))))))))

(deftest canonical-native-and-common-requests-execute-through-existing-fixtures
  (doseq [provider [:claude :codex] surface [:native :common]]
    (fixture/with-fixture [cwd {"text" "FOUR"}]
      (let [host {:binary fixture/fixture-binary}
            result (case surface
                     :common (core/run! (example/one-shot-request provider cwd) host)
                     :native ((case provider :claude claude/query! :codex codex/exec!)
                              (example/native-options provider cwd) host))]
        (is (= :completed (:status result)))
        (is (= provider (:provider result)))
        (is (= "FOUR" (if (= :common surface) (:text result)
                         (case provider :claude (get-in result [:result "result"])
                                        :codex (:last-message result)))))
        (is (false? (fixture/fixture-alive? cwd)))))))

(deftest canonical-managed-openings-own-one-turn-and-explicit-cleanup
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {"managed" true "turn_cases" [{"text" "FOUR"}]}]
      (let [req (assoc (example/opening-request provider cwd) :binary (:binary (opening/opening provider cwd)))
            _ (.setExecutable (io/file (:binary req)) true)
            opened (session/open! req 5000) handle (:handle opened)]
        (try
          (is (= :opened (:status opened)))
          (fixture/wait-ready! cwd)
          (let [turn (session/start-turn! handle {:prompt example/prompt})
                result (session/await-turn turn 2000)]
            (is (= :completed (:status result)))
            (is (= "FOUR" (:answer result)))
            (is (= 1 (count (turns/inputs provider cwd)))))
          (is (= :closed (:status (session/close! handle))))
          (is (false? (fixture/fixture-alive? cwd)))
          (finally (when handle (session/close! handle))))))))
