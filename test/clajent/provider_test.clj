(ns clajent.provider-test
  "The provider registry the one-turn path reads."
  (:require [clojure.test :refer [deftest is testing]]
            [clajent.core :as core]
            [clajent.internal.evidence :as evidence]
            [clajent.internal.provider :as provider]
            [clajent.process-test :refer [with-fixture fixture-binary]]))

(def required-keys
  [:name :executable :capabilities :option-keys :validate-options
   :argv :artifacts :artifact-flags :retained-types :observe :event :usage-keys
   :terminal-error :final-text :context-size])

(deftest entries-hold-what-the-one-turn-path-asks
  (is (= [:claude :codex :gemini] (provider/names)))
  (doseq [[k entry] provider/entries]
    (is (= k (:name entry)))
    (is (= (name k) (:executable entry)))
    (is (empty? (remove #(contains? entry %) required-keys)) (pr-str k))
    (is (= #{:structured-output :resume :interrupt :sandbox} (set (keys (:capabilities entry)))))
    (is (set? (:option-keys entry))))
  (testing "providers with a native namespace and hermetic rules"
    (doseq [k [:claude :codex]]
      (is (every? #(contains? (provider/get k) %) [:native-schema-key :native-result :hermetic])))))

(deftest an-unknown-provider-is-refused-with-the-registered-names
  (let [request {:provider :pi :cwd "/" :prompt "hello"}
        error (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e e)))]
    (doseq [e [(error #(core/plan request)) (error #(core/start! request))
               (error #(core/conversation (dissoc request :prompt)))]]
      (is (= {:kind :unsupported-configuration :path [:provider] :provider :pi
              :providers [:claude :codex :gemini]}
             (ex-data e)))
      (is (re-find #":pi.*\[:claude :codex :gemini\]" (ex-message e))))
    (is (= :invalid-input (:kind (ex-data (error #(evidence/observe :pi {} {"type" "x"}))))))
    (is (nil? (provider/get :pi)))))

(deftest a-registered-entry-runs-a-turn-without-other-changes
  (with-fixture [cwd {}]
    (let [entry (assoc (provider/get :claude) :name :echo :executable "echo-cli")]
      (with-redefs [provider/entries (assoc provider/entries :echo entry)]
        (let [request {:provider :echo :cwd cwd :prompt "hello"}
              plan (core/plan request)
              result (core/run! request {:binary fixture-binary})]
          (is (= [:claude :codex :echo :gemini] (provider/names)))
          (is (= "echo-cli" (:executable plan)))
          (is (= :echo (:provider plan)))
          (is (= :completed (:status result)) (pr-str (:error result)))
          (is (= :echo (:provider result)))
          (is (= :echo (get-in result [:session :provider])))
          (testing "a session of another provider is refused"
            (is (= :invalid-input
                   (try (core/plan (assoc request :session {:provider :claude :id "s"})) nil
                        (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))))
          (testing "an entry without hermetic rules refuses a hermetic :context"
            (with-redefs [provider/entries (assoc provider/entries :echo (dissoc entry :hermetic))]
              (is (= {:kind :unsupported-configuration :path [:context :mode] :provider :echo}
                     (try (core/plan (assoc request :context {:mode :hermetic})) nil
                          (catch clojure.lang.ExceptionInfo e (ex-data e)))))
              (is (= {:mode :ambient}
                     (:context (core/plan (assoc request :context {:mode :ambient}))))))))))))
