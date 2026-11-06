(ns clajent.codex-initialize-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clajent.internal.codex-initialize :as initialize]
            [clajent.internal.codex-connection :as connection]
            [clajent.codex-connection-test :as peer]))

(defrecord Native [extension])
(defn failure [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e [(.getMessage e) (ex-data e)])))
(def invalid-cases
  [[{} 1 {:kind :invalid-input}]
   [peer/client 0 {:kind :invalid-input}]
   [peer/client nil {:kind :invalid-input}]
   [peer/client 1.0 {:kind :invalid-input}]
   [peer/client (inc (bigint Integer/MAX_VALUE)) {:kind :invalid-input}]
   [(assoc peer/client "clientInfo" {"name" "x"}) 1 {:kind :invalid-input}]
   [(assoc peer/client "capabilities" false) 1 {:kind :invalid-input :reason :experimental-capability}]
   [(assoc peer/client "capabilities" {"experimentalApi" nil}) 1 {:kind :invalid-input :reason :experimental-capability}]
   [(assoc peer/client "capabilities" {"experimentalApi" "true"}) 1 {:kind :invalid-input :reason :experimental-capability}]])

(deftest pure-direct-domain-and-identical-return
  (doseq [params [peer/client
                  {"clientInfo" {"name" "" "version" "\u0000" "future" nil}}
                  (assoc peer/client "capabilities" nil)
                  (assoc peer/client "capabilities" {})
                  (assoc peer/client "capabilities" {"experimentalApi" false "future" [nil false]})
                  (assoc peer/client "capabilities" {"experimentalApi" true})
                  (assoc peer/client "capabilities" {"ExperimentalApi" nil})
                  (assoc (->Native identity) "clientInfo" (assoc (->Native false) "name" "" "version" ""))
                  (assoc peer/client "future" identity)]]
    (doseq [wait [1 Integer/MAX_VALUE]]
      (is (identical? params (initialize/validate! params wait)))))
  ;; The shared input authority deliberately does not claim JSON encodability.
  (is (initialize/timeout? 1N))
  (is (not (initialize/timeout? -1))))

(deftest extraction-preserves-direct-errors-before-any-state-or-write
  (doseq [[params wait data] invalid-cases]
    (let [expected [(if (:reason data) "Invalid experimental capability"
                       "Client info and a positive bounded handshake wait are required") data]
          state (atom {:phase :open})
          mutations (atom 0)
          conn {:state state :lock (Object.)}]
      (add-watch state :changes (fn [& _] (swap! mutations inc)))
      (with-redefs [connection/request! (fn [& _] (throw (AssertionError. "No RPC")))
                    connection/notify! (fn [& _] (throw (AssertionError. "No write")))
                    connection/close! (fn [& _] (throw (AssertionError. "No close")))]
        (is (= expected (failure #(initialize/validate! params wait))))
        (is (= expected (failure #(connection/initialize! conn params wait))))
        (is (= {:phase :open} @state))
        (is (zero? @mutations))))))

(deftest rejected-input-leaves-owned-peer-open-for-exact-handshake
  (doseq [caps [::absent nil {"experimentalApi" false "future" [false nil "λ"]}
               {"experimentalApi" true}]]
    (peer/with-peer [conn cwd {}]
      (let [before (connection/snapshot conn)
            params (cond-> peer/client (not= ::absent caps) (assoc "capabilities" caps))]
        (doseq [[invalid wait _] invalid-cases]
          (is (= :invalid-input (get-in (failure #(connection/initialize! conn invalid wait)) [1 :kind]))))
        (is (= before (connection/snapshot conn)))
        (is (not (.exists (io/file cwd "seen.jsonl"))))
        (is (= :ok (:status (connection/initialize! conn params 2000))))
        (is (= params (get (first (peer/seen cwd)) "params")))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (= (true? (get caps "experimentalApi")) (:experimental-api? @(:state conn))))))))
