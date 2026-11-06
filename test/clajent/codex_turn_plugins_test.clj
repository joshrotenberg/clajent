(ns clajent.codex-turn-plugins-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.data.json :as json]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-turn-test :as support]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.jsonl :as jsonl]
            [clajent.internal.process :as process]))
(def thread-id "019b1e96-6935-7a02-a61e-325504b0b832")
(def selection ["future-plugin λ" "" "future-plugin λ" " second "])
(defn turn-calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(deftest nullable-literal-ordered-vector-domain
  (is (not (contains? (turn/params thread-id "literal") "disabledPluginIds")))
  (doseq [value [nil [] [""] selection]]
    (let [wire (turn/params thread-id "literal" {:disabled-plugin-ids value})]
      (is (contains? wire "disabledPluginIds"))
      (is (= value (get wire "disabledPluginIds")))
      (is (not (contains? wire "disabled-plugin-ids"))))))
(deftest malformed-values-and-aliases-fail-before-admission
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [value [false true "one" :one 7 {} #{"one"} '("one") [nil] [false] [7] [:one] [["one"]] ["nul\u0000"]]]
      (is (= {:kind :invalid-input :path [:disabled-plugin-ids] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {:disabled-plugin-ids value})))))
    (doseq [key [:disabledPluginIds "disabledPluginIds" "disabled-plugin-ids"]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key []})))))))
(deftest actual-child-wire-retains-selection-clearing-null-and-omitted-reuse
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd)
          opts [{:disabled-plugin-ids selection :output-schema false :model nil :effort "low" :summary "none"
                 :cwd "relative" :service-tier "future" :service-tier-for-turn "default"
                 :approval-policy "never" :approvals-reviewer "user" :permissions nil
                 :sandbox-policy {"type" "readOnly" "networkAccess" false}}
                {} {:disabled-plugin-ids []} {:disabled-plugin-ids nil} :legacy]
          results (mapv (fn [options]
                          (deref (:result (if (= options :legacy) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)
          wire (mapv #(get % "params") (turn-calls cwd))]
      (is (= (repeat 5 :completed) (map :status results)))
      (is (= wire (mapv :start-params results)))
      (is (= selection (get (first wire) "disabledPluginIds")))
      (is (false? (get (first wire) "outputSchema")))
      (is (not (contains? (second wire) "disabledPluginIds")))
      (is (= [] (get (nth wire 2) "disabledPluginIds")))
      (is (contains? (nth wire 3) "disabledPluginIds"))
      (is (nil? (get (nth wire 3) "disabledPluginIds")))
      (is (not (contains? (last wire) "disabledPluginIds")))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest oversized-selection-releases-lease-and-allows-clearing-request
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd)
          error (support/cause #(turn/start! conn ref "literal"
                                            {:disabled-plugin-ids [(apply str (repeat jsonl/frame-limit-bytes "x"))]}))]
      (is (= :write-too-large (:reason error)))
      (is (< (count (pr-str error)) 400))
      (is (nil? (:owner @(:consumer conn))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (empty? (turn-calls cwd)))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "reuse" {:disabled-plugin-ids []})) 2000 ::stuck)))))))
(deftest close-during-selection-encoding-is-responsive-and-never-sends
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "turn/start" (get value "method")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start! conn ref "literal" {:disabled-plugin-ids selection})))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (map? (deref (future (connection/snapshot conn)) 500 ::stuck)))
            (is (= true (deref (future (connection/close! conn)) 500 ::stuck)))
            (deliver release true)
            (let [error (deref task 2000 ::stuck) done (deref (:done conn) 4000 ::stuck)]
              (is (= :local-close (:reason error)))
              (is (= :closed (:phase done)))
              (is (nil? (:owner @(:consumer conn))))
              (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
              (is (empty? (turn-calls cwd)))
              (is (false? (fixture/fixture-alive? cwd))))
            (finally (deliver release true))))))))
