(ns clajent.protocol.schema-test
  (:require
   [clajent.protocol.schema :as schema]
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

(deftest maps-are-open
  (is (nil? (schema/explain {:event :session/closed :session/id "s1" :extra "fine"}))))
