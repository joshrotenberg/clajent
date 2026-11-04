(ns clajent.protocol.model-test
  (:require
   [clajent.protocol.model :as model]
   [clojure.test :refer [deftest is testing]]))

(defn fold [events]
  (reduce model/apply-event {:sessions {}} (map-indexed (fn [i e] (assoc e :seq (inc i) :ts (* 1000 (inc i)))) events)))

(def created {:event :session/created :session/id "s1" :session {:provider :claude :cwd "/w" :title "t"}})

(deftest session-lifecycle
  (let [v (fold [created
                 {:event :session/opened :session/id "s1" :provider :claude :options {:provider :claude :cwd "/w"}}
                 {:event :session/turn-started :session/id "s1" :turn/id "t1" :prompt "hi"}])]
    (is (= :running (get-in v [:sessions "s1" :status])))
    (is (= ["t1"] (get-in v [:sessions "s1" :active])))
    (is (= {:provider :claude :cwd "/w"} (get-in v [:sessions "s1" :options]))))
  (testing "a pending request makes it :waiting until decided"
    (let [base [created {:event :session/opened :session/id "s1" :provider :claude :options {}}
                {:event :session/turn-started :session/id "s1" :turn/id "t1" :prompt "hi"}
                {:event :session/approval-requested :session/id "s1" :turn/id "t1" :request-id "r1" :tool "Write" :detail "a.txt"}]]
      (is (= :waiting (get-in (fold base) [:sessions "s1" :status])))
      (is (= :running (get-in (fold (conj base {:event :session/approval-decided :session/id "s1" :turn/id "t1"
                                                 :request-id "r1" :tool "Write" :decision :allow :by "user"}))
                              [:sessions "s1" :status])))))
  (testing "completion clears the turn and its requests"
    (let [v (fold [created {:event :session/opened :session/id "s1" :provider :claude :options {}}
                   {:event :session/turn-started :session/id "s1" :turn/id "t1" :prompt "hi"}
                   {:event :session/approval-requested :session/id "s1" :turn/id "t1" :request-id "r1" :tool "Write" :detail ""}
                   {:event :session/turn-completed :session/id "s1" :turn/id "t1"
                    :result {:status :completed :answer "done" :error nil}}])]
      (is (= :idle (get-in v [:sessions "s1" :status])))
      (is (empty? (get-in v [:sessions "s1" :pending])))
      (is (= :completed (get-in v [:sessions "s1" :last-result]))))))

(deftest queued-turns-keep-it-running
  (let [v (fold [created {:event :session/opened :session/id "s1" :provider :claude :options {}}
                 {:event :session/turn-started :session/id "s1" :turn/id "t1" :prompt "a"}
                 {:event :session/turn-started :session/id "s1" :turn/id "t2" :prompt "b"}
                 {:event :session/turn-completed :session/id "s1" :turn/id "t1" :result {:status :completed :answer "x" :error nil}}])]
    (is (= :running (get-in v [:sessions "s1" :status])))
    (is (= ["t2"] (get-in v [:sessions "s1" :active])))))

(deftest terminal-status-survives-late-completion
  (let [v (fold [created {:event :session/opened :session/id "s1" :provider :claude :options {}}
                 {:event :session/turn-started :session/id "s1" :turn/id "t1" :prompt "a"}
                 {:event :session/failed :session/id "s1" :error "exited"}
                 {:event :session/turn-completed :session/id "s1" :turn/id "t1" :result {:status :closed :answer nil :error "x"}}])]
    (is (= :failed (get-in v [:sessions "s1" :status])))))

(deftest final-message-is-logged-once
  (let [v (fold [created {:event :session/opened :session/id "s1" :provider :claude :options {}}
                 {:event :session/turn-started :session/id "s1" :turn/id "t1" :prompt "a"}
                 {:event :session/activity :session/id "s1" :turn/id "t1" :text "· The answer is 4"}
                 {:event :session/turn-completed :session/id "s1" :turn/id "t1" :result {:status :completed :answer "The answer is 4" :error nil}}])
        texts (map :text (get-in v [:sessions "s1" :log]))]
    (is (= "◇ The answer is 4" (last texts)))
    (is (not-any? #{"· The answer is 4"} texts))))

(deftest snapshots-and-checkpoints-replace-the-view
  (let [v {:sessions {"x" {:id "x"}}}]
    (is (= v (model/apply-event {:sessions {}} {:event :kernel/snapshot :view v})))
    (is (= v (model/apply-event {:sessions {}} {:event :kernel/checkpoint :view v})))))

(deftest unknown-events-and-sessions-change-nothing
  (let [v (fold [created])]
    (is (= v (model/apply-event v {:event :ext/something})))
    (is (= v (model/apply-event v {:event :session/activity :session/id "nope" :text "x"})))))
