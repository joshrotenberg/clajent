(ns clajent.codex-thread-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-connection :as connection]
            [clajent.codex-connection-test :as peer]))

(defn error-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest typed-thread-start-mapping-and-omission
  (is (= {} (thread/params {})))
  (let [granular {"granular" {"rules" false "sandbox_approval" true "mcp_elicitations" true
                             "request_permissions" false "skill_approval" true}}
        options {:cwd "/fixture" :model "-literal-model" :model-provider "custom"
                 :approval-policy granular :approvals-reviewer "auto_review"
                 :sandbox "read-only" :ephemeral false :base-instructions ""
                 :developer-instructions "line one\nλ" :config {"future" [1 nil false]}
                 :personality "none" :service-name "fixture" :service-tier "custom"
                 :session-start-source "clear" :thread-source "library"}
        params (thread/params options)]
    (is (= 15 (count params)))
    (is (= granular (get params "approvalPolicy")))
    (is (= "-literal-model" (get params "model")))
    (is (= false (get params "ephemeral")))
    (is (= "" (get params "baseInstructions")))
    (is (= {"future" [1 nil false]} (get params "config")))
    (is (= "clear" (get params "sessionStartSource")))
    (is (= "line one\nλ" (get params "developerInstructions"))))
  (doseq [policy ["untrusted" "on-request" "never"]]
    (is (= policy (get (thread/params {:approval-policy policy}) "approvalPolicy")))))

(deftest invalid-options-fail-before-thread-rpc-admission
  (doseq [options [nil [] {:cwd "relative"} {:model nil} {:model " "} {:ephemeral nil}
                   {:ephemeral "true"} {:sandbox "readOnly"} {:approval-policy "on-failure"}
                   {:approval-policy {"granular" {"rules" true}}}
                   {:approval-policy {"granular" {"rules" true "sandbox_approval" true "mcp_elicitations" true "extra" false}}}
                   {:config {:keyword "key"}} {:personality "custom"} {:session-start-source "other"}
                   {:base-instructions 1} {:developer-instructions "bad\u0000value"} {:prompt "unsupported"}]]
    (is (= :invalid-input (:kind (error-data #(thread/params options)))) options))
  (peer/with-peer [conn cwd {}]
    (peer/init! conn cwd)
    (let [before (connection/snapshot conn)]
      (is (= :invalid-input (:kind (error-data #(thread/start! conn {:model nil})))))
      (is (= (:sent-count before) (:sent-count (connection/snapshot conn))))
      (is (= (get-in before [:rpc :next-id]) (get-in (connection/snapshot conn) [:rpc :next-id])))
      (is (= ["initialize" "initialized"] (mapv #(get % "method") (peer/seen cwd))))))
  (peer/with-peer [conn cwd {}]
    (is (= :connection-not-ready (:reason (error-data #(thread/start! conn {})))))
    (is (not (.exists (io/file cwd "seen.jsonl"))))))

(deftest thread-creation-binds-only-rpc-identity-and-preserves-native-response
  (peer/with-peer [conn cwd {"thread_cases" [{"id" "019B1E96-6935-7A02-A61E-325504B0B832"}
                                            {"id" "019b1e96-6935-7a02-a61e-325504b0b834"}]}]
    (peer/init! conn cwd)
    (let [options {:cwd cwd :model "requested-fixture-model" :model-provider "fixture-provider"
                   :approval-policy "never" :sandbox "read-only" :ephemeral true}
          a (thread/start! conn options)
          ra (deref (:result a) 2000 ::stuck)
          b (thread/start! conn {})
          rb (deref (:result b) 2000 ::stuck)
          requests (filter #(= "thread/start" (get % "method")) (peer/seen cwd))]
      (is (= :written (:status (deref (:written a) 1000 ::stuck))))
      (is (= :created (:status ra) (:status rb)))
      (is (= "019B1E96-6935-7A02-A61E-325504B0B832" (get-in ra [:thread :id])))
      (is (= "019b1e96-6935-7a02-a61e-325504b0b834" (get-in rb [:thread :id])))
      (is (= :codex (get-in ra [:thread :provider])))
      (is (= (:connection-id (connection/snapshot conn)) (get-in ra [:thread :connection-id])))
      (is (= "effective-fixture-model" (get-in ra [:native "result" "model"])))
      (is (= {"kept" true} (get-in ra [:native "result" "thread" "extra"])))
      (is (= (thread/params options) (get (first requests) "params")))
      (is (= {} (get (second requests) "params")))
      (is (= ra @(:result a)))
      (is (= :ready (:phase (connection/snapshot conn))))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (let [notifications (loop [frames []]
                            (if-let [frame (connection/next-message! conn 30)]
                              (recur (conj frames frame)) frames))]
        (is (= 4 (count (filter #(= "thread/started" (:method %)) notifications))))))))

(deftest invalid-thread-identities-and-rpc-errors-never-fall-back-to-notifications
  (doseq [case [{"id" "named-thread"} {"id" nil} {"id" 42} {"mode" "missing-id"}
                {"mode" "rpc-error"}]]
    (peer/with-peer [conn cwd {"thread_cases" [case]}]
      (peer/init! conn cwd)
      (let [op (thread/start! conn {}) result (deref (:result op) 2000 ::stuck)]
        (is (= :failed (:status result)))
        (is (not (contains? result :thread)))
        (is (= (if (= "rpc-error" (get case "mode")) :rpc :protocol) (get-in result [:error :kind])))
        (is (some? (:native result)))
        (when (= "rpc-error" (get case "mode"))
          (is (= -32001 (get-in result [:error :rpc-error "code"])))
          (is (contains? (get-in result [:error :rpc-error]) "data")))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
        (let [echo (connection/request! conn "echo" "connection remains usable")]
          (is (= "connection remains usable" (:result (deref (:reply echo) 1000 ::stuck)))))
        (is (= 1 (count (filter #(= "thread/start" (get % "method")) (peer/seen cwd)))))))))

(deftest eof-before-thread-reply-resolves-operation-without-binding-an-id
  (peer/with-peer [conn cwd {"thread_cases" [{"mode" "eof"}]}]
    (peer/init! conn cwd)
    (let [op (thread/start! conn {}) result (deref (:result op) 3000 ::stuck)]
      (is (= :closed (:status result)))
      (is (= :eof (get-in result [:error :reason])))
      (is (not (contains? result :thread)))
      (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
      (is (= result @(:result op))))))
