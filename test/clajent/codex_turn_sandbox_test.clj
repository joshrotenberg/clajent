(ns clajent.codex-turn-sandbox-test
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
(def policies [{"type" "dangerFullAccess"} {"type" "readOnly"}
               {"type" "readOnly" "networkAccess" false} {"type" "readOnly" "networkAccess" true}
               {"type" "externalSandbox"} {"type" "externalSandbox" "networkAccess" "restricted"}
               {"type" "externalSandbox" "networkAccess" "enabled"} {"type" "workspaceWrite"}
               {"type" "workspaceWrite" "writableRoots" [] "networkAccess" false
                "excludeSlashTmp" false "excludeTmpdirEnvVar" true}
               {"type" "workspaceWrite" "writableRoots" ["/nonexistent/../literal λ" "/"]}])
(defrecord Policy [type])
(def invalid-policies
  [false :read-only "read-only" {} {:type "readOnly"} (->Policy "readOnly")
   {"type" "future"} {"type" "readOnly" "networkAccess" nil}
   {"type" "readOnly" "networkAccess" "false"} {"type" "dangerFullAccess" "networkAccess" false}
   {"type" "externalSandbox" "networkAccess" false} {"type" "externalSandbox" "networkAccess" "future"}
   {"type" "workspaceWrite" "excludeSlashTmp" nil} {"type" "workspaceWrite" "excludeTmpdirEnvVar" 1}
   {"type" "workspaceWrite" "writableRoots" nil} {"type" "workspaceWrite" "writableRoots" '("/")}
   {"type" "workspaceWrite" "writableRoots" ["relative"]}
   {"type" "workspaceWrite" "writableRoots" ["/nul\u0000"]}
   {"type" "workspaceWrite" "writableRoots" [false]}
   {"type" "workspaceWrite" "extra" false}])
(defn turn-calls [cwd] (filter #(= "turn/start" (get % "method")) (peer/seen cwd)))
(deftest supported-literal-policies-and-null-selection-conflicts
  (doseq [policy policies]
    (is (= policy (get (turn/params thread-id "literal" {:sandbox-policy policy}) "sandboxPolicy")))
    (is (= policy (get (turn/params thread-id "literal" {:sandbox-policy policy :permissions nil}) "sandboxPolicy")))
    (is (= {:kind :invalid-input :path [:permissions :sandbox-policy] :reason :conflicting-options}
           (support/cause #(turn/params thread-id "literal" {:permissions "profile" :sandbox-policy policy})))))
  (doseq [value [nil "" " future profile λ "]]
    (is (= value (get (turn/params thread-id "literal" {:permissions value :sandbox-policy nil}) "permissions"))))
  (doseq [[key native] [[:permissions "permissions"] [:sandbox-policy "sandboxPolicy"]]]
    (is (not (contains? (turn/params thread-id "literal") native)))
    (is (contains? (turn/params thread-id "literal" {key nil}) native))
    (is (nil? (get (turn/params thread-id "literal" {key nil}) native)))))
(deftest invalid-policy-profile-and-conflicts-fail-before-admission
  (with-redefs [connection/claim-messages! (fn [& _] (throw (AssertionError. "Must not claim")))
                connection/request! (fn [& _] (throw (AssertionError. "Must not write")))
                process/daemon! (fn [& _] (throw (AssertionError. "Must not launch")))]
    (doseq [[key values] [[:permissions [false true 7 [] {} :profile "nul\u0000"]]
                          [:sandbox-policy invalid-policies]] value values]
      (is (= {:kind :invalid-input :path [key] :reason :invalid-value}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key value})))))
    (doseq [key [:sandboxPolicy "sandboxPolicy" "permissions"]]
      (is (= {:kind :invalid-input :path [key] :reason :unsupported-option}
             (support/cause #(turn/start! nil {:id thread-id} "literal" {key nil})))))
    (is (= :conflicting-options
           (:reason (support/cause #(turn/start! nil {:id thread-id} "literal"
                                               {:permissions "" :sandbox-policy {"type" "readOnly"}})))))))
(deftest real-wire-retains-variants-null-omission-legacy-and-current-options
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create-experimental! conn cwd)
          opts (concat (map #(hash-map :sandbox-policy %) policies)
                       [{:permissions "no-local-lookup λ" :sandbox-policy nil :approval-policy "never"
                         :approvals-reviewer "user" :cwd "relative" :service-tier "future"
                         :service-tier-for-turn "default" :model nil :effort "low" :summary "none"
                         :output-schema false}
                        {:permissions nil :sandbox-policy nil} {} :legacy])
          results (mapv (fn [options]
                          (deref (:result (if (= options :legacy) (turn/start! conn ref "literal")
                                             (turn/start! conn ref "literal" options))) 2000 ::stuck)) opts)
          wire (mapv #(get % "params") (turn-calls cwd))]
      (is (every? #(= :completed (:status %)) results))
      (is (= wire (mapv :start-params results)))
      (is (= policies (mapv #(get % "sandboxPolicy") (take (count policies) wire))))
      (is (= "no-local-lookup λ" (get (nth wire (count policies)) "permissions")))
      (is (false? (get (nth wire (count policies)) "outputSchema")))
      (doseq [native ["permissions" "sandboxPolicy"]]
        (is (contains? (nth wire (inc (count policies))) native))
        (is (nil? (get (nth wire (inc (count policies))) native))))
      (doseq [request (take-last 2 wire) native ["permissions" "sandboxPolicy"]]
        (is (not (contains? request native))))
      (is (= :ready (:phase (connection/snapshot conn)))))))
(deftest oversize-policy-releases-lease-without-write-and-permits-reuse
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd)
          error (support/cause #(turn/start! conn ref "literal"
                                            {:sandbox-policy {"type" "workspaceWrite"
                                                              "writableRoots" [(str "/" (apply str (repeat jsonl/frame-limit-bytes "x")))]}}))]
      (is (= :write-too-large (:reason error)))
      (is (< (count (pr-str error)) 400))
      (is (nil? (:owner @(:consumer conn))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (empty? (turn-calls cwd)))
      (is (= :completed (:status (deref (:result (turn/start! conn ref "reuse" {:sandbox-policy {"type" "readOnly"}})) 2000 ::stuck)))))))
(deftest close-during-policy-encoding-never-writes-and-stops-child
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "turn/start" (get value "method")) (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(turn/start! conn ref "literal" {:sandbox-policy (last policies)})))]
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
