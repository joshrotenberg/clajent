(ns clajent.claude-structured-turn-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clajent.internal.claude-duplex :as duplex]
            [clajent.internal.claude-turn :as turn]
            [clajent.claude-duplex-options-test :as setup]
            [clajent.claude-turn-test :as turns]
            [clajent.process-test :as fixture]
            [clajent.session :as session]
            [clajent.session-test :as opening]
            [clajent.turn-request-test :as common-fixture]
            [clajent.session-result-test :as guards]))

(def values [nil false true 7 1.25M "" " {\"looks\":1} " [] {} [nil false {"λ" "line\n\u0000"}]])

(deftest requested-structured-presence-values-and-original-root-identity-survive-reuse
  (setup/with-options [conn cwd {"managed" true "turn_cases"
                                (mapv #(hash-map "omit_result" true "structured_output" %) values)}
                      {:json-schema false}]
    (is (true? (:structured-output-requested? conn)))
    (is (not (contains? (duplex/snapshot conn) :structured-output-requested?)))
    (doseq [[index expected] (map-indexed vector values)]
      (let [op (turn/start! conn "explicit caller start") r (deref (:result op) 2000 ::stuck)
            raw (get-in r [:native :terminal "structured_output"])]
        (is (= :completed (:status r)))
        (is (contains? r :data))
        (is (= expected (:data r)))
        (is (identical? raw (:data r)))
        (is (nil? (:text r)))
        (is (nil? (:error r)))
        (is (= index (:turn-index r)))
        (is (= "synthetic-session" (get-in r [:session :id])))
        (is (= (:connection-id (duplex/snapshot conn)) (get-in r [:session :connection-id])))
        (is (= (str "terminal-" (inc index)) (get-in r [:native :terminal "uuid"])))
        (is (= :completed (:phase (turn/snapshot op))))
        (is (= :ready (:phase (duplex/snapshot conn))))
        (is (= (inc index) (count (turns/seen cwd))))))))

(deftest missing-structured-failed-and-malformed-text-never-promote-output
  (doseq [[case reason]
          [[{"text" "{\"looks\":true}"} :missing-structured-output]
           [{"omit_result" true} :missing-structured-output]
           [{"structured_output" false "text" nil} :missing-final-answer]
           [{"structured_output" nil "text" 42} :missing-final-answer]
           [{"structured_output" {} "is_error" true "subtype" "error_during_execution"} :turn-failed]]]
    (setup/with-options [conn cwd {"managed" true "turn_cases" [case {"structured_output" false}]}
                        {:json-schema {}}]
      (let [r (deref (:result (turn/start! conn "first")) 2000 ::stuck)]
        (is (= :failed (:status r)))
        (is (= reason (get-in r [:error :reason])))
        (is (not (contains? r :data)))
        (is (= :ready (:phase (duplex/snapshot conn))))
        (let [next-r (deref (:result (turn/start! conn "explicit reuse")) 2000 ::stuck)]
          (is (= :completed (:status next-r)))
          (is (= false (:data next-r)))
          (is (= 1 (:turn-index next-r)))
          (is (= 2 (count (turns/seen cwd)))))))))

(deftest unrequested-structured-field-stays-raw-and-legacy-missing-text-is-still-failed
  (setup/with-options [conn cwd {"managed" true "turn_cases"
                                [{"omit_result" true "structured_output" false}
                                 {"structured_output" nil "text" " actual text "}]}
                      {}]
    (is (false? (:structured-output-requested? conn)))
    (let [r (deref (:result (turn/start! conn "first")) 2000 ::stuck)]
      (is (= :failed (:status r)))
      (is (= :missing-final-answer (get-in r [:error :reason])))
      (is (not (contains? r :data))))
    (let [r (deref (:result (turn/start! conn "second")) 2000 ::stuck)]
      (is (= :completed (:status r)))
      (is (= " actual text " (:text r)))
      (is (not (contains? r :data)))
      (is (contains? (get-in r [:native :terminal]) "structured_output")))))

(deftest foreign-child-and-replayed-structured-terminals-cannot-replace-current-root
  (setup/with-options [conn cwd {"managed" true "orphan_result" true
                                "turn_cases"
                                [{"omit_result" true "structured_output" {"root" 1}
                                  "extra_events" [{"type" "result" "subtype" "success" "is_error" false
                                                   "session_id" "foreign-session" "structured_output" "FOREIGN"}
                                                  {"type" "result" "subtype" "success" "is_error" false
                                                   "session_id" "synthetic-session" "parent_tool_use_id" "child"
                                                   "structured_output" "CHILD"}]}
                                 {"repeat_previous" true "omit_result" true "structured_output" false}]}
                      {:json-schema true}]
    (fixture/wait-file! cwd "orphan-sent")
    (loop [n 0]
      (when (< (:queued-messages (duplex/snapshot conn)) 4)
        (when (> n 300) (throw (ex-info "Fixture orphan gate unavailable" {})))
        (Thread/sleep 5) (recur (inc n))))
    (let [first-op (turn/start! conn "first") first-r (deref (:result first-op) 2000 ::stuck)
          second-r (deref (:result (turn/start! conn "second")) 2000 ::stuck)]
      (is (= {"root" 1} (:data first-r)))
      (is (= false (:data second-r)))
      (is (= :completed (:status first-r) (:status second-r)))
      (is (= [0 1] (mapv :turn-index [first-r second-r])))
      (is (= (:session first-r) (:session second-r)))
      (is (= "terminal-2" (get-in second-r [:native :terminal "uuid"])))
      (is (identical? first-r (deref (:result first-op) 1 nil)))
      (is (= 2 (count (turns/seen cwd)))))))

(deftest common-text-wait-does-not-invent-an-answer-for-structured-only-native-completion
  (fixture/with-fixture [cwd {"managed" true "turn_cases" [{"omit_result" true "structured_output" false}
                                                          {"structured_output" nil "text" " exact text "} {}]}]
    (let [request (assoc-in (opening/opening :claude cwd) [:provider-options :json-schema] false)
          _ (.setExecutable (io/file (:binary request)) true)
          opened (session/open! request 5000) h (:handle opened)]
      (try
        (is (= :opened (:status opened)))
        (fixture/wait-ready! cwd)
        (let [op (session/start-turn! h {:prompt "first"}) raw (deref (get-in (session/turn-signals op) [:native :result]) 2000 ::stuck)]
          (is (= :completed (:status raw)))
          (is (= false (:data raw)))
          (is (= {:kind :unsupported-configuration :stage :turn-result :reason :structured-only-result}
                 (guards/no-new-effects (common-fixture/error #(session/await-turn op 1)))))
          (is (= :completed (:status raw)))
          (is (true? (get-in (session/snapshot h) [:connection :alive?])))
          (let [r (session/await-turn (session/start-turn! h {:prompt "second"}) 2000)]
            (is (= :completed (:status r)))
            (is (= " exact text " (:answer r)))
            (is (not (contains? r :data)))
            (is (= 1 (get-in r [:identity :local-turn-index]))))
          (let [r (session/await-turn (session/start-turn! h {:prompt "missing requested output"}) 2000)]
            (is (= :failed (:status r)))
            (is (nil? (:answer r)))
            (is (= :missing-structured-output (get-in r [:error :reason])))))
        (finally (when h (session/close! h))))
      (is (false? (fixture/fixture-alive? cwd))))))

(deftest structured-terminal-retains-existing-byte-bound-and-stopped-child-on-overflow
  (setup/with-options [conn cwd {"managed" true "turn_cases" [{"structured_output" (apply str (repeat 1048576 "x"))}]}
                      {:json-schema {}}]
    (let [r (deref (:result (turn/start! conn "one")) 4000 ::stuck)
          closed (deref (:done conn) 5000 ::stuck)]
      (is (= :closed (:status r)))
      (is (= :frame-too-large (get-in r [:error :reason])))
      (is (not (contains? r :data)))
      (is (= :closed (:phase closed)))
      (is (false? (fixture/fixture-alive? cwd)))
      (is (= 1 (count (turns/seen cwd)))))))
