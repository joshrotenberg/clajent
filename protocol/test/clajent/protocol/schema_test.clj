(ns clajent.protocol.schema-test
  (:require
   [clajent.protocol.schema :as schema]
   [clajent.protocol.schema.tasks]
   [clojure.test :refer [deftest is]]))

(deftest valid-events-pass
  (is (nil? (schema/explain {:event :session/turn-started :session/id "s1" :turn/id "t1" :prompt "hi"})))
  (is (nil? (schema/explain {:event :session/approval-requested :session/id "s1" :turn/id "t1"
                             :request-id 0 :tool "commandExecution" :detail "ls"}))))

(deftest missing-or-wrong-keys-fail
  (is (some? (schema/explain {:event :session/turn-started :session/id "s1" :prompt "hi"})))
  (is (some? (schema/explain {:event :session/approval-decided :session/id "s1" :turn/id "t1"
                              :request-id "r" :tool "x" :decision :maybe :by nil}))))

(deftest kernel-namespaces-are-closed
  (is (some? (schema/explain {:event :session/invented :session/id "s1"})))
  (is (some? (schema/explain {:event :kernel/whatever}))))

(deftest extension-events-only-need-an-envelope
  (is (nil? (schema/explain {:event :scheduler/tick :anything 1})))
  (is (some? (schema/explain {:event "not-a-keyword"}))))

(deftest task-events-match-their-schemas
  (is (nil? (schema/explain {:event :task/created :task/id "k-1" :title "t" :spec {}})))
  (is (nil? (schema/explain {:event :task/finished :task/id "k-1" :status :succeeded :reason nil})))
  (is (some? (schema/explain {:event :task/finished :task/id "k-1" :status :running :reason nil}))
      "a task finishes only with a finished status")
  (is (some? (schema/explain {:event :task/attempt-started :task/id "k-1" :attempt 1 :prompt "p"}))
      "an attempt names its turn"))

(deftest registering-task-schemas-closes-the-task-namespace
  (is (some? (schema/explain {:event :task/invented :task/id "k-1"}))))

(deftest maps-are-open
  (is (nil? (schema/explain {:event :session/closed :session/id "s1" :extra "fine"}))))
