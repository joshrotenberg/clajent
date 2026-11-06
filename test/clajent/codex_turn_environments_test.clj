(ns clajent.codex-turn-environments-test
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
(def context [{"environmentId" "remote-windows" "cwd" "C:\\work\\..\\λ"
               "runtimeWorkspaceRoots" ["C:\\work" "C:\\work" "\\\\server\\share\\work"]}
              {"environmentId" "local" "cwd" "/literal/../λ"}
              {"environmentId" "future-env" "cwd" "relative raw path" "runtimeWorkspaceRoots" nil}])
(defrecord Entry [environmentId cwd])
(def invalid-contexts
  [false "local" {} '("local") #{"local"} [nil] [false] ["local"]
   [(->Entry "local" "/work")] [{}] [{"cwd" "/work"}] [{"environmentId" "local"}]
   [{:environmentId "local" :cwd "/work"}] [{"environmentId" nil "cwd" "/work"}]
   [{"environmentId" "local" "cwd" nil}] [{"environmentId" "local" "cwd" false}]
   [{"environmentId" "nul\u0000" "cwd" "/work"}] [{"environmentId" "local" "cwd" "nul\u0000"}]
   [{"environmentId" "local" "cwd" "/work" "runtimeWorkspaceRoots" false}]
   [{"environmentId" "local" "cwd" "/work" "runtimeWorkspaceRoots" '("/work")}]
   [{"environmentId" "local" "cwd" "/work" "runtimeWorkspaceRoots" [nil]}]
   [{"environmentId" "local" "cwd" "/work" "runtimeWorkspaceRoots" ["nul\u0000"]}]
   [{"environmentId" "local" "cwd" "/work" "extra" nil}]
   [{"environmentId" "same" "cwd" "/one"} {"environmentId" "same" "cwd" "C:\\two"}]])
(defn turn-calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(deftest exact-environment-domain-and-presence
  (is (not (contains? (turn/params thread-id "literal") "environments")))
  (doseq [value [nil [] context [{"environmentId" "" "cwd" "" "runtimeWorkspaceRoots" []}]]]
    (let [wire (turn/params thread-id "literal" {:environments value})]
      (is (contains? wire "environments"))
      (is (= value (get wire "environments")))
      (is (= [{"type" "text" "text" "literal"}] (get wire "input"))))))
(deftest malformed-environments-and-aliases-reject-before-admission
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [value invalid-contexts]
      (is (= {:kind :invalid-input :path [:environments] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {:environments value})))))
    (doseq [key ["environments" :environment :environment-ids]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key nil})))))))
(deftest actual-wire-retains-environments-separate-from-root-prompt-and-reuses
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          opts [{:environments context :additional-context {"source" {"kind" "untrusted" "value" "text"}}
                 :responsesapi-client-metadata {"source" "ui"}
                 :collaboration-mode {"mode" "default" "settings" {"model" "nested"}}
                 :client-user-message-id "ui" :turn-trigger "user"
                 :output-schema false :model nil :effort "low" :summary "none" :cwd "relative"
                 :service-tier "future" :service-tier-for-turn "default" :approval-policy "never"
                 :approvals-reviewer "user" :permissions nil :sandbox-policy {"type" "readOnly"}
                 :disabled-plugin-ids [] :runtime-workspace-roots ["/top-level-root"]}
                {} {:environments []} {:environments nil} :legacy]
          results (mapv (fn [options]
                          (deref (:result (if (= options :legacy) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)
          wire (mapv #(get % "params") (turn-calls cwd))]
      (is (= (repeat 5 :completed) (map :status results)))
      (is (= wire (mapv :start-params results)))
      (is (= context (get (first wire) "environments")))
      (is (every? #(= [{"type" "text" "text" "literal"}] (get % "input")) wire))
      (is (false? (get (first wire) "outputSchema")))
      (is (not (contains? (second wire) "environments")))
      (is (= [] (get (nth wire 2) "environments")))
      (is (not (contains? (nth (get (first wire) "environments") 1) "runtimeWorkspaceRoots")))
      (is (= ["/top-level-root"] (get (first wire) "runtimeWorkspaceRoots")))
      (is (= cwd (:result (deref (:reply (connection/request! conn "fixture/cwd" {})) 2000 ::stuck))))
      (is (contains? (nth wire 3) "environments"))
      (is (nil? (get (nth wire 3) "environments")))
      (is (not (contains? (last wire) "environments")))
      ;; The fixture's plain answer does not prove native environment adoption.
      (is (every? #(= "Final fixture answer" (:text %)) results))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest oversized-environments-releases-lease-and-permits-reuse
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          error (support/cause #(turn/start! conn ref "literal"
                                            {:environments [{"environmentId" "local" "cwd" "/work"
                                                           "runtimeWorkspaceRoots" [(apply str (repeat jsonl/frame-limit-bytes "x"))]}]}))]
      (is (= :write-too-large (:reason error)))
      (is (< (count (pr-str error)) 400))
      (is (nil? (:owner @(:consumer conn))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (empty? (turn-calls cwd)))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "reuse" {:environments []})) 2000 ::stuck)))))))
(deftest close-during-environment-encoding-is-responsive-and-never-sends
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "turn/start" (get value "method")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start! conn ref "literal" {:environments context})))]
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
