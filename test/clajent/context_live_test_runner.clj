(ns clajent.context-live-test-runner
  "Opt-in proof that a hermetic :context keeps ambient context out of a real
  turn: per provider, an ambient control turn and a hermetic turn, each with a
  marker in every ambient source. Never part of the default suite."
  (:require [clajent.context-live-support :as context]
            [clajent.live-support :as live]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]]))

(def ^:dynamic *providers* #{:claude :codex})

(defn check-provider! [provider]
  (when (and (live/live-enabled?) (contains? *providers* provider))
    (let [control (context/run-turn! provider :ambient)
          sealed (context/run-turn! provider :hermetic)]
      (println "Live context evidence:" (pr-str {:provider provider :ambient control :hermetic sealed}))
      (testing "the ambient control sees every marker, so their absence from the hermetic turn means something"
        (is (= :completed (:status control)))
        (is (= [] (:missing control)))
        (is (true? (:home-ok? control)) "the turn ran printenv")
        (is (= "1" (:live-tests-env control))))
      (testing "the hermetic turn sees only the house rules"
        (is (= :completed (:status sealed)))
        (is (true? (:house-marker-ok? sealed)) "the house rules reach the turn")
        (is (= [] (:found sealed)) "no ambient marker reaches the turn")
        (is (= [] (:other-markers sealed)))
        (is (true? (:home-ok? sealed)) "the turn ran printenv")
        (is (str/blank? (:live-tests-env sealed)) "a variable outside the allowlist is not passed")))))

(deftest claude-hermetic-context-live (check-provider! :claude))
(deftest codex-hermetic-context-live (check-provider! :codex))

(defn -main [& args]
  (if-not (live/live-enabled?)
    (println "Live tests skipped; set CLAJENT_LIVE_TESTS=1 to run an ambient and a hermetic turn per provider.")
    (let [r (binding [*providers* (live/providers args)] (run-tests 'clajent.context-live-test-runner))]
      (shutdown-agents)
      (when (pos? (+ (:fail r) (:error r))) (System/exit 1)))))
