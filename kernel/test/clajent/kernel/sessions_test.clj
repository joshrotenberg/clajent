(ns clajent.kernel.sessions-test
  "Sessions against clajent's CLI doubles (test/fixtures): real processes and
   protocols, no provider or model calls."
  (:require
   [clajent.kernel.core :as core]
   [clajent.kernel.events :as events]
   [clajent.kernel.registry :refer [register!]]
   [clajent.kernel.sessions :as sessions]
   [clajent.kernel.test-support :as ts :refer [session]]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each ts/with-kernel)

(def answers {:managed true :turn_cases [{:text "FOUR"} {:text "EIGHT"}]})

(defn- permissions [& requests]
  {:managed true :turn_cases [{:mode "controlled" :permissions (vec requests)}]})

(defn- code-of [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:code (ex-data e)))))

(deftest open-records-options-and-turns-complete
  (let [id (ts/open-claude! answers :model "test-model")
        s (session id)]
    (is (= :idle (:status s)))
    (is (= {:provider :claude :model "test-model" :binary ts/claude-double}
           (select-keys (:options s) [:provider :model :binary])))
    (is (true? (get-in s [:options :provider-options :permission-prompts?])))
    (let [{turn-id :turn/id} (sessions/prompt! id "2+2?")]
      (is (re-find #"^t-" turn-id))
      (is (= {:status :completed :answer "FOUR" :error nil} (ts/await-turn-result turn-id)))
      (let [mine (filter #(= turn-id (:turn/id %)) (ts/events-of :id id))]
        (is (seq (filter #(= :session/native (:event %)) mine)))
        (is (= #{:root :side} (set (keep :queue mine))))
        (is (seq (filter #(= :session/activity (:event %)) mine)))))
    (testing "the provider session id is recorded"
      (is (= "synthetic-session" (:provider-session-id (session id)))))))

(deftest approvals-by-policy-and-by-turn
  (register! :test/guard {:kind :interceptor :point :session/permission
                          :handler #(when (re-find #"rm -rf" (get-in % [:request :detail]))
                                      (assoc % :decision :deny :by :test/guard))})
  (let [dir (ts/double-dir (permissions {:id "ask-1" :input {:file_path "notes.txt"}}
                                        {:id "ask-2" :input {:command "rm -rf build"}}))
        {id :session/id} (sessions/create! {:provider :claude :cwd dir :binary ts/claude-double})
        _ (ts/await-status id #{:idle})
        {turn-id :turn/id} (sessions/prompt! id "tidy up")]
    (is (ts/wait-until #(get-in (session id) [:pending "ask-1"])))
    (is (ts/wait-until #(some (fn [e] (and (= "ask-2" (:request-id e)) (= ":test/guard" (:by e))))
                              (ts/events-of :kinds #{:session/approval-decided}))))
    (testing "a reply naming another turn is refused"
      (is (= :not-found (code-of #(sessions/approve! id {:request-id "ask-1" :turn/id "t-other"})))))
    (is (= :allow (:decision (sessions/approve! id {:request-id "ask-1" :turn/id turn-id :by "tester"}))))
    (testing "without a request id the oldest pending one is answered, until none is left"
      ;; the double also asks once at startup ("permission-1")
      (while (seq (:pending (session id))) (sessions/approve! id {}))
      (is (= :not-found (code-of #(sessions/approve! id {})))))
    (spit (io/file dir "finish-turn") "")
    (is (= :completed (:status (ts/await-turn-result turn-id))))
    (is (empty? (:pending (session id))))
    (is (every? (set (keep :by (ts/events-of :kinds #{:session/approval-decided}))) [":test/guard" "tester"]))))

(deftest interrupt-and-timeout
  (let [cfg {:managed true :turn_cases [{:mode "controlled"} {:mode "controlled"} {:text "after"}]
             :control_cases [{:complete_after_ack true}]}
        id (ts/open-claude! cfg)]
    (testing "interrupt by request"
      (let [{t1 :turn/id} (sessions/prompt! id "long")]
        (Thread/sleep 300)
        (is (= :interrupt-requested (:status (sessions/interrupt! id t1))))
        (is (= :failed (:status (ts/await-turn-result t1))))))
    (testing "a turn past its timeout is interrupted and reported as :timeout"
      (let [{t2 :turn/id} (sessions/prompt! id "long" :timeout-ms 300)]
        (is (= :timeout (:status (ts/await-turn-result t2))))
        (is (some #(and (= t2 (:turn/id %)) (= :timeout (:reason %)))
                  (ts/events-of :kinds #{:session/interrupt-requested})))))
    (is (= "after" (:answer (ts/await-turn-result (:turn/id (sessions/prompt! id "next"))))))))

(deftest busy-and-vetoed
  (let [id (ts/open-claude! {:managed true :turn_cases (vec (repeat 6 {:mode "controlled"}))})]
    (dotimes [_ 5] (sessions/prompt! id "p"))
    (is (= :busy (code-of #(sessions/prompt! id "p")))))
  (register! :test/no {:kind :interceptor :point :session/create :handler #(assoc % :veto "closed for the day")})
  (is (= :vetoed (code-of #(sessions/create! {:provider :claude}))))
  (is (seq (ts/events-of :kinds #{:session/rejected}))))

(deftest a-process-that-dies-fails-the-session
  (let [id (ts/open-claude! {:managed true :turn_cases [{:mode "eof"}]})]
    (sessions/prompt! id "exit please")
    (is (ts/await-status id #{:failed} :timeout-ms 8000))
    (is (re-find #"exited" (:error (session id))))
    (Thread/sleep 300)
    (is (= :failed (:status (session id))) "the late turn result does not revive it")))

(deftest a-closed-session-is-not-reported-as-failed
  (let [id (ts/open-claude! answers)]
    (sessions/close! id)
    (is (ts/await-status id #{:closed}))
    (Thread/sleep 1500)
    (is (empty? (ts/events-of :kinds #{:session/failed} :id id)))))

(deftest codex-approvals
  (let [dir (ts/double-dir {:turn_cases [{:mode "controlled" :approvals [{:id "apv-1" :params {:command "ls -la"}}]}]
                            :control_cases [{:complete_after_ack true}]})
        {id :session/id} (sessions/create! {:provider :codex :cwd dir :binary ts/codex-double})]
    (is (ts/await-status id #{:idle}))
    (is (some? (:provider-session-id (session id))))
    (let [{turn-id :turn/id} (sessions/prompt! id "list files")]
      (is (ts/wait-until #(get-in (session id) [:pending "apv-1"])))
      (is (= "ls -la" (get-in (session id) [:pending "apv-1" :detail])))
      (sessions/deny! id {:request-id "apv-1" :turn/id turn-id})
      (is (ts/wait-until #(.exists (io/file dir "approval-response-1"))))
      (sessions/interrupt! id turn-id)
      (is (some? (ts/await-turn-result turn-id))))))

(deftest restart-detaches-and-resume-reopens-with-the-same-options
  (let [journal (str (ts/temp-dir) "/j.edn")]
    (core/reset-state!)
    (ts/start-kernel! :journal journal)
    ;; resume needs a real-looking Claude session id, which clajent validates
    (let [id (ts/open-claude! (assoc answers :session "6f1c3c4e-2b0a-4c55-9a77-0d5d1d9b7e21") :model "kept")]
      (is (= "FOUR" (:answer (ts/await-turn-result (:turn/id (sessions/prompt! id "first"))))))
      (testing "after a restart the open session is detached"
        (core/reset-state!)
        (ts/check-events!)
        (ts/start-kernel! :journal journal)
        (is (= :detached (:status (session id)))))
      (testing "resume reopens with the recorded options, not the defaults"
        (is (= :reattaching (:status (sessions/resume! id))))
        (is (ts/await-status id #{:idle}))
        (is (= "kept" (get-in (session id) [:options :model])))
        (is (some? (:answer (ts/await-turn-result (:turn/id (sessions/prompt! id "again"))))))))))
