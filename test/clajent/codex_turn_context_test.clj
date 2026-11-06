(ns clajent.codex-turn-context-test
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
(def context {"opaque λ" {"kind" "untrusted" "value" "raw\n$(literal)\u0000"}
              "" {"kind" "application" "value" ""}
              "source\u0000" {"kind" "application" "value" " literal "}})
(defrecord Entry [kind value])
(defrecord Context [])
(def invalid-contexts
  [false "context" [] '("context") #{"context"} (->Context) {:source {"kind" "untrusted" "value" "text"}}
   {"source" nil} {"source" false} {"source" "text"} {"source" []}
   {"source" (->Entry "untrusted" "text")} {"source" {:kind "untrusted" :value "text"}}
   {"source" {"kind" "untrusted"}} {"source" {"value" "text"}}
   {"source" {"kind" nil "value" "text"}} {"source" {"kind" "future" "value" "text"}}
   {"source" {"kind" :untrusted "value" "text"}}
   {"source" {"kind" "untrusted" "value" nil}} {"source" {"kind" "untrusted" "value" false}}
   {"source" {"kind" "untrusted" "value" ["text"]}}
   {"source" {"kind" "untrusted" "value" "text" "extra" false}}])
(defn turn-calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(deftest exact-typed-json-domain-and-presence
  (is (not (contains? (turn/params thread-id "literal") "additionalContext")))
  (doseq [value [nil {} context]]
    (let [wire (turn/params thread-id "literal" {:additional-context value})]
      (is (contains? wire "additionalContext"))
      (is (= value (get wire "additionalContext")))
      (is (= [{"type" "text" "text" "literal"}] (get wire "input"))))))
(deftest malformed-context-and-aliases-reject-before-admission
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [value invalid-contexts]
      (is (= {:kind :invalid-input :path [:additional-context] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {:additional-context value})))))
    (doseq [key [:additionalContext "additionalContext" "additional-context"]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key nil})))))))
(deftest actual-wire-retains-context-separate-from-root-prompt-and-reuses
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          opts [{:additional-context context :client-user-message-id "ui" :turn-trigger "user"
                 :output-schema false :model nil :effort "low" :summary "none" :cwd "relative"
                 :service-tier "future" :service-tier-for-turn "default" :approval-policy "never"
                 :approvals-reviewer "user" :permissions nil :sandbox-policy {"type" "readOnly"}
                 :disabled-plugin-ids [] :runtime-workspace-roots []}
                {} {:additional-context {}} {:additional-context nil} :legacy]
          results (mapv (fn [options]
                          (deref (:result (if (= options :legacy) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)
          wire (mapv #(get % "params") (turn-calls cwd))]
      (is (= (repeat 5 :completed) (map :status results)))
      (is (= wire (mapv :start-params results)))
      (is (= context (get (first wire) "additionalContext")))
      (is (every? #(= [{"type" "text" "text" "literal"}] (get % "input")) wire))
      (is (false? (get (first wire) "outputSchema")))
      (is (not (contains? (second wire) "additionalContext")))
      (is (= {} (get (nth wire 2) "additionalContext")))
      (is (contains? (nth wire 3) "additionalContext"))
      (is (nil? (get (nth wire 3) "additionalContext")))
      (is (not (contains? (last wire) "additionalContext")))
      ;; The fixture's plain answer does not prove native context adoption.
      (is (every? #(= "Final fixture answer" (:text %)) results))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest oversized-context-releases-lease-and-permits-reuse
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          error (support/cause #(turn/start! conn ref "literal"
                                            {:additional-context {"source" {"kind" "untrusted"
                                                                            "value" (apply str (repeat jsonl/frame-limit-bytes "x"))}}}))]
      (is (= :write-too-large (:reason error)))
      (is (< (count (pr-str error)) 400))
      (is (nil? (:owner @(:consumer conn))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (empty? (turn-calls cwd)))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "reuse" {:additional-context {}})) 2000 ::stuck)))))))
(deftest close-during-context-encoding-is-responsive-and-never-sends
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "turn/start" (get value "method")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start! conn ref "literal" {:additional-context context})))]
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
