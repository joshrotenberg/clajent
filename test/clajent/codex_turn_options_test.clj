(ns clajent.codex-turn-options-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-turn-test :as support]
            [clajent.process-test :as fixture]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.process :as process]))
(def thread-id "019b1e96-6935-7a02-a61e-325504b0b832")
(defrecord Options [model])
(def invalid-options [nil false [] "model" (->Options "m")
                      {:model 42} {:model false} {:model "bad\u0000model"}
                      {:effort ""} {:effort false} {:effort :high} {:effort "bad\u0000effort"}
                      {:summary "future"} {:summary false} {:summary :auto}
                      {:thread-id thread-id} {:threadId thread-id} {"model" "m"}
                      {:input []} {:unknown nil} {:output-schema {:type "object"}}])
(deftest exact-presence-and-native-string-domain
  (let [base {"threadId" thread-id "input" [{"type" "text" "text" "literal λ"}]}]
    (is (= base (turn/params thread-id "literal λ")))
    (is (= base (turn/params thread-id "literal λ" {})))
    (is (= (assoc base "model" nil "effort" nil "summary" nil)
           (turn/params thread-id "literal λ" {:model nil :effort nil :summary nil})))
    (is (= (assoc base "model" "" "effort" " future λ ")
           (turn/params thread-id "literal λ" {:model "" :effort " future λ "})))
    (is (= " " (get (turn/params thread-id "literal λ" {:effort " "}) "effort")))
    (doseq [summary ["auto" "concise" "detailed" "none"]]
      (is (= summary (get (turn/params thread-id "literal λ" {:summary summary}) "summary"))))))
(deftest invalid-options-reject-before-lease-rpc-or-worker-admission
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [options invalid-options]
      (let [cause (support/cause #(turn/start! nil {:id thread-id} "literal" options))]
        (is (= :invalid-input (:kind cause)) (pr-str options))
        (is (vector? (:path cause)))))
    (is (= :invalid-input (:kind (support/cause #(turn/params "bad" "literal" {})))))))
(deftest real-wire-legacy-explicit-null-and-sequential-reuse
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd)
          literal "λ\n$(literal)"
          overrides {:model "future/model λ" :effort "provider-effort" :summary "none"}
          nulls {:model nil :effort nil :summary nil}
          results (mapv (fn [opts]
                          (let [op (if (= opts :legacy) (turn/start! conn ref literal)
                                       (turn/start! conn ref literal opts))]
                            (deref (:result op) 2000 ::stuck))) [:legacy overrides nulls {}])
          wire (mapv #(get % "params") (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
          expected [(turn/params (:id ref) literal)
                    (turn/params (:id ref) literal overrides)
                    (turn/params (:id ref) literal nulls)
                    (turn/params (:id ref) literal)]]
      (is (= [:completed :completed :completed :completed] (mapv :status results)))
      (is (= expected wire))
      (is (= expected (mapv :start-params results)))
      (is (= ["turn-1" "turn-2" "turn-3" "turn-4"] (mapv :turn-id results)))
      (is (not (contains? (first wire) "model")))
      (is (contains? (nth wire 2) "model"))
      (is (nil? (get (nth wire 2) "model")))
      (is (not (contains? (last wire) "model")))
      (is (every? nil? (map :usage results)))
      (is (not-any? #(contains? % :model) results))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest invalid-options-do-not-write-on-ready-peer-and-valid-overlap-stays-busy
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "gated"} {}]}]
    (let [ref (support/create! conn cwd) before (count (peer/seen cwd))]
      (doseq [opts invalid-options]
        (is (= :invalid-input (:kind (support/cause #(turn/start! conn ref "literal" opts))))))
      (is (= before (count (peer/seen cwd))))
      (let [op (turn/start! conn ref "first" {:model "future" :effort nil})]
        (fixture/wait-file! cwd "turn-ready")
        (is (= :busy (:kind (support/cause #(turn/start! conn ref "overlap" {:summary "none"})))))
        (is (= 1 (count (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))))
        (spit (io/file cwd "turn-release") "")
        (is (= :completed (:status (deref (:result op) 2000 ::stuck)))))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "reuse" {:summary nil})) 2000 ::stuck)))))))
(deftest native-rejection-retains-intent-and-never-retries
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "rpc-error"}]}]
    (let [ref (support/create! conn cwd) options {:model "unavailable" :effort "future" :summary "auto"}
          r (deref (:result (turn/start! conn ref "literal" options)) 2000 ::stuck)]
      (is (= :failed (:status r)))
      (is (= :rpc (get-in r [:error :kind])))
      (is (= (turn/params (:id ref) "literal" options) (:start-params r)))
      (is (= 1 (count (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))))
      (is (= :closed (:phase (deref (:done conn) 4000 ::stuck)))))))
