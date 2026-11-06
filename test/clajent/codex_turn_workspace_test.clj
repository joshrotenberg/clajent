(ns clajent.codex-turn-workspace-test
  (:require [clojure.test :refer [deftest is]]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-turn-test :as support]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.process :as process]))
(def thread-id "019b1e96-6935-7a02-a61e-325504b0b832")
(def fields [[:cwd "cwd"] [:service-tier "serviceTier"] [:service-tier-for-turn "serviceTierForTurn"]])
(deftest nullable-literal-fields-have-distinct-native-names
  (doseq [[key native] fields]
    (is (not (contains? (turn/params thread-id "literal") native)))
    (doseq [value [nil "" " relative/../λ " "default" "future-tier"]]
      (let [wire (turn/params thread-id "literal" {key value})]
        (is (contains? wire native))
        (is (= value (get wire native))))))
  (let [wire (turn/params thread-id "literal" {:cwd "./literal λ" :service-tier "future-sticky"
                                              :service-tier-for-turn "default" :output-schema false})]
    (is (= "./literal λ" (get wire "cwd")))
    (is (= "future-sticky" (get wire "serviceTier")))
    (is (= "default" (get wire "serviceTierForTurn")))
    (is (false? (get wire "outputSchema")))
    (is (not (contains? wire "service-tier")))
    (is (not (contains? wire "service-tier-for-turn")))))
(deftest invalid-values-and-native-key-aliases-do-not-admit
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [[key _] fields value [false true 7 :default [] {} "nul\u0000value"]]
      (is (= {:kind :invalid-input :path [key] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key value})))))
    (doseq [key ["cwd" "serviceTier" "serviceTierForTurn" :serviceTier :serviceTierForTurn :working-dir]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key nil})))))))
(defn child-cwd [conn]
  (:result (deref (:reply (connection/request! conn "fixture/cwd" {})) 2000 ::stuck)))
(deftest real-wire-retains-tier-separation-without-process-chdir-or-injected-resets
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) pid (:pid (connection/snapshot conn))
          options [{:cwd "nonexistent/../literal λ" :service-tier "future-sticky" :service-tier-for-turn "default"
                    :model nil :effort "low" :summary "none" :output-schema false}
                   {} {:cwd nil :service-tier nil :service-tier-for-turn nil} :legacy]
          _ (is (= cwd (child-cwd conn)))
          results (mapv (fn [opts]
                          (let [op (if (= :legacy opts) (turn/start! conn ref "literal")
                                       (turn/start! conn ref "literal" opts))
                                r (deref (:result op) 2000 ::stuck)]
                            (is (= cwd (child-cwd conn)))
                            (is (= pid (:pid (connection/snapshot conn)))) r)) options)
          wire (mapv #(get % "params") (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))]
      (is (= [:completed :completed :completed :completed] (mapv :status results)))
      (is (= wire (mapv :start-params results)))
      (is (= "nonexistent/../literal λ" (get (first wire) "cwd")))
      (is (= "future-sticky" (get (first wire) "serviceTier")))
      (is (= "default" (get (first wire) "serviceTierForTurn")))
      (is (false? (get (first wire) "outputSchema")))
      (doseq [[_ native] fields]
        (is (not (contains? (second wire) native)))
        (is (contains? (nth wire 2) native))
        (is (nil? (get (nth wire 2) native)))
        (is (not (contains? (last wire) native))))
      (is (every? nil? (map :cost-usd results)))
      (is (not-any? #(or (contains? % :service-tier) (contains? % :cwd)) results))
      (is (= :ready (:phase (connection/snapshot conn)))))))
