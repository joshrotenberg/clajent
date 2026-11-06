(ns clajent.codex-structured-live-harness-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clajent.live-support :as live]
            [clajent.codex-structured-live-support :as structured]
            [clajent.codex-connection-test :as peer]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]))
(def marker "CLAJENT_JSON_fixture_λ")
(def answer (json/write-str {"marker" marker "value" 7}))
(defn exercise! [cwd timeout]
  (structured/exercise! {:binary peer/binary :cwd cwd} (structured/thread-options cwd) marker timeout))
(defn calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(deftest exact-gate-before-native-launch
  (with-redefs [live/live-enabled? (constantly false)
                connection/open! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [f [structured/run-smoke! #(exercise! "/tmp" 100)]]
      (is (= :live-tests-disabled (try (f) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))))))
(deftest independent-exact-final-json-contract
  (is (true? (structured/answer-valid? marker answer)))
  (doseq [text [nil "" "not JSON" "[]" "null" (str answer " {}") (str "```json\n" answer "\n```")
                (json/write-str {"marker" "wrong" "value" 7})
                (json/write-str {"marker" marker "value" 7.0})
                (json/write-str {"marker" marker "value" "7"})
                (json/write-str {"marker" marker "value" 8})
                (json/write-str {"marker" marker})
                (json/write-str {"marker" marker "value" 7 "extra" false})]]
    (is (false? (structured/answer-valid? marker text)))))
(deftest scoped-final-wire-controls-and-saved-evidence
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd {"turn_cases" [{"text" answer}]}]
      (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
        (try
          (is (= :completed (:status r)))
          (is (true? (:terminal-scoped? r)))
          (is (true? (:answer-valid? r)))
          (is (true? (:no-observed-actions? r)))
          (is (= "completed" (:terminal-native-status r)))
          (is (= 1 (count (calls cwd))))
          (is (= (:start-params r) (get (first (calls cwd)) "params")))
          (is (= (structured/schema marker) (get-in r [:start-params "outputSchema"])))
          (is (= "never" (get-in r [:start-params "approvalPolicy"])))
          (is (= "user" (get-in r [:start-params "approvalsReviewer"])))
          (is (= {"type" "readOnly"} (get-in r [:start-params "sandboxPolicy"])))
          (is (= false (get-in r [:requested-thread-settings :config "features.shell_tool"])))
          (is (= {"model" "effective-fixture-model" "modelProvider" "fixture-provider"
                  "approvalPolicy" "never" "approvalsReviewer" "user" "sandbox" {"type" "readOnly"}}
                 (:observed-thread-settings r)))
          (is (= :unknown (:effective-model r)))
          (is (= :unknown (:cost-usd r)))
          (is (= :closed (:closed-phase r)))
          (is (false? (:child-alive? r)))
          (is (some #(= :completed (:status %)) (:trace (edn/read-string (slurp file)))))
          (finally (.delete file)))))))
(deftest completed-wrong-json-rejected-with-no-fallback
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [text ["not JSON" (json/write-str {"marker" "wrong" "value" 7})]]
      (fixture/with-fixture [cwd {"turn_cases" [{"text" text}]}]
        (let [r (exercise! cwd 2000) file (io/file (:diagnostic-file r))]
          (try
            (is (= :failed (:status r)))
            (is (= :completed (:terminal-status r)))
            (is (false? (:answer-valid? r)))
            (is (= 1 (count (calls cwd))))
            (is (false? (:child-alive? r)))
            (finally (.delete file))))))))
(deftest rejected-missing-failed-and-action-cases-remain-failed
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [case [{"mode" "rpc-error"} {"omit_final" true} {"text" answer "status" "failed"}
                  {"mode" "controlled"} {"text" answer "action_type" "commandExecution"}]]
      (fixture/with-fixture [cwd {"turn_cases" [case]}]
        (let [r (exercise! cwd 500) file (io/file (:diagnostic-file r))]
          (try
            (is (= :failed (:status r)))
            (is (= 1 (count (calls cwd))))
            (is (false? (:child-alive? r)))
            (when (= "controlled" (get case "mode"))
              (is (= :harness-timeout (get-in r [:error :kind]))))
            (when (get case "action_type")
              (is (= :unexpected-action (get-in r [:error :reason]))))
            (finally (.delete file))))))))
