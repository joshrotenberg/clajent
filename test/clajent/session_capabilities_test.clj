(ns clajent.session-capabilities-test
  (:require [clojure.test :refer [deftest is]]
            [clajent.internal.session-capabilities :as capability]
            [clajent.internal.session :as session]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.codex-experimental :as experimental]
            [clajent.turn-request-test :as support]))

(defrecord Descriptor [provider])
(def claude (capability/descriptor :claude))
(def codex (capability/descriptor :codex))
(def cases
  [[claude true] [codex true] [nil false] [{} false] [(->Descriptor :claude) false]
   [(assoc claude :provider :codex) false]
   [(assoc claude :ready? true) false]
   [(assoc-in codex [:common :interrupt!] :acknowledges-completion) false]
   [(update codex :common dissoc :await-control) false]
   [(assoc-in codex [:native-only :queue :requires] false) false]
   [(assoc-in codex [:native-only :queue :source-version] "future") false]
   [(assoc-in claude [:unsupported :steer] :implemented) false]
   [(assoc-in claude [:unexposed :serialized-reference] :implemented) false]
   [(assoc-in codex [:native-only :queue :grant] true) false]
   [(assoc-in codex [:text-options :experimental-fields] :automatic) false]])

(deftest provider-contracts-describe-client-boundaries
  (is (= (:common claude) (:common codex)))
  (is (= :public (:surface claude)))
  (is (= :implemented-client-contract (:source codex)))
  (is (= :no-options-container (:text-options claude)))
  (is (= {:validation :native-authority :experimental-fields :initialize-experimental-api-true}
         (:text-options codex)))
  (is (= {:permission-reply :implemented} (:native-only claude)))
  (is (= :implemented (get-in codex [:native-only :steer])))
  (is (= :unsupported (get-in claude [:unsupported :steer])))
  (is (= :unsupported (get-in claude [:unsupported :queue])))
  (is (= :initialize-experimental-api-true (get-in codex [:native-only :queue :requires])))
  (is (= "0.162.0" (get-in codex [:native-only :queue :source-version])))
  (is (= (:unexposed claude) (:unexposed codex)))
  (doseq [[value valid?] cases]
    (is (= valid? (nil? (capability/check value)))))
  (let [report (capability/check (assoc-in codex [:native-only :queue :requires] "secret"))]
    (is (= {:problems [{:path [:native-only :queue :requires] :reason :invalid-value}]} report)))
  (is (= {:kind :invalid-input :path [:provider] :reason :invalid-value}
         (support/error #(capability/descriptor (Object.))))))

(deftest immutable-handle-provider-needs-no-native-resource-access
  (doseq [provider [:claude :codex]]
    (let [unreadable (reify clojure.lang.IDeref
                       (deref [_] (throw (AssertionError. "No state read"))))
          handle (session/->OwnedSession {:state unreadable :session-state unreadable}
                                        {:provider provider} unreadable 1 unreadable)]
      (support/no-turn-effects
       (with-redefs [stdio/snapshot (fn [& _] (throw (AssertionError. "No snapshot")))
                     experimental/validate-turn-state! (fn [& _] (throw (AssertionError. "No capability gate")))]
         (is (= (capability/descriptor provider) (session/capabilities handle)))))))
  (doseq [wrong [nil {} {:provider :claude} (Object.)]]
    (is (= {:kind :invalid-input :path [:handle] :reason :invalid-value}
           (support/error #(session/capabilities wrong))))))

(deftest descriptors-stay-static-across-owned-close-and-opt-in
  (doseq [[provider opt-in] [[:claude false] [:codex false] [:codex true]]]
    (support/with-session [h conn cwd provider {} opt-in]
      (let [before @(:state conn) consumer @(:consumer conn)
            descriptor (support/no-turn-effects (session/capabilities h))]
        (is (= (capability/descriptor provider) descriptor))
        (is (= before @(:state conn)))
        (is (= consumer @(:consumer conn)))
        (is (= :closed (:status (session/close! h))))
        (is (= descriptor (support/no-turn-effects (session/capabilities h))))))))
