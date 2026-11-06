(ns clajent.codex-turn-schema-test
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
(def schema {"type" "object" "properties" {"answer" {"type" "string" "enum" ["λ" "literal\u0000"]}}
             "required" ["answer"] "additionalProperties" false
             "x-native" {"values" [nil false true 17 1.25 "future"]}})
(defrecord Schema [type])
(def invalid-values [(Object.) (fn [] nil) {:type "object"} {"properties" {:answer {}}}
                     [nil :keyword] #{"x"} '("x") (->Schema "object") {"nested" (->Schema "object")}
                     Double/NaN Double/POSITIVE_INFINITY Float/NEGATIVE_INFINITY 1/2])
(defn turn-calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(deftest literal-json-domain-presence-and-native-field-name
  (let [base (turn/params thread-id "literal")]
    (is (not (contains? base "outputSchema")))
    (doseq [value [schema false true nil {} ["raw" 3] "not-validated-as-schema" 7]]
      (let [wire (turn/params thread-id "literal" {:output-schema value :model nil :summary "none"})]
        (is (contains? wire "outputSchema"))
        (is (= value (get wire "outputSchema")))
        (is (not (contains? wire "output-schema")))
        (is (nil? (get wire "model")))))))
(deftest non-json-rejects-before-admission-with-bounded-errors
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [value invalid-values]
      (is (= {:kind :invalid-input :path [:output-schema] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {:output-schema value})))))))
(deftest real-schema-false-null-legacy-and-combined-options-wire
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd)
          opts [{:output-schema schema :effort "low" :summary "none"}
                {:output-schema false} {:output-schema nil} :legacy]
          results (mapv (fn [options]
                          (deref (:result (if (= :legacy options) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)
          wire (mapv #(get % "params") (turn-calls cwd))]
      (is (= [:completed :completed :completed :completed] (mapv :status results)))
      (is (= [schema false nil] (mapv #(get % "outputSchema") (take 3 wire))))
      (is (every? #(contains? % "outputSchema") (take 3 wire)))
      (is (not (contains? (last wire) "outputSchema")))
      (is (= wire (mapv :start-params results)))
      (is (= "low" (get (first wire) "effort")))
      ;; A schema-valid request does not make the fixture's plain answer structured.
      (is (every? #(= "Final fixture answer" (:text %)) results))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest exact-byte-limit-and-oversize-release-owned-lease
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd)
          id (get-in (connection/snapshot conn) [:rpc :next-id])
          base (alength (.getBytes (json/write-str {"id" id "method" "turn/start"
                                                    "params" (turn/params (:id ref) "literal" {:output-schema {"description" ""}})}) "UTF-8"))
          description (apply str (repeat (- jsonl/frame-limit-bytes base) "x"))
          op (turn/start! conn ref "literal" {:output-schema {"description" description}})]
      (is (= :written (:status (deref (:written op) 2000 ::stuck))))
      (is (= :completed (:status (deref (:result op) 2000 ::stuck))))
      (let [before (count (turn-calls cwd))
            error (support/cause #(turn/start! conn ref "literal" {:output-schema {"description" (str description "xx")}}))]
        (is (= :write-too-large (:reason error)))
        (is (= jsonl/frame-limit-bytes (:limit-bytes error)))
        (is (< (count (pr-str error)) 400))
        (is (nil? (:owner @(:consumer conn))))
        (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
        (is (= before (count (turn-calls cwd))))
        (is (= :ready (:phase (connection/snapshot conn)))))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "reuse" {:output-schema true})) 2000 ::stuck)))))))
(deftest close-during-schema-encoding-is-responsive-and-never-sends
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "turn/start" (get value "method")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start! conn ref "literal" {:output-schema schema})))]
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
