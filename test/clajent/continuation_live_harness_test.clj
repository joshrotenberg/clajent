(ns clajent.continuation-live-harness-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clajent.internal.claude-turn :as turn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clajent.live-support :as live]
            [clajent.continuation-live-support :as continuation]
            [clajent.process-test :as fixture]
            [clajent.claude-duplex-test :as peer]
            [clajent.internal.claude-duplex :as claude]))

(def id "c5bcce9c-3562-4d6f-b665-447d9b410333")
(def token "CLAJENT_RECALL_synthetic-λ")
(def settings {"managed" true "session" id "turn_cases" [{"text" token}]})
(def diagnostics (atom []))
(use-fixtures :each (fn [test] (reset! diagnostics [])
                      (try (test) (finally (doseq [file @diagnostics] (.delete (io/file file)))))))
(defn exercise! [settings token timeout]
  (let [r (continuation/exercise! settings token timeout)]
    (when-let [file (:diagnostic-file r)] (swap! diagnostics conj file)) r))
(defn launch [cwd] (assoc (continuation/options cwd id) :binary peer/binary))

(deftest gate-and-persistence-intent
  (with-redefs [live/live-enabled? (constantly false)
                claude/open! (fn [_] (throw (AssertionError. "Must not launch")))]
    (doseq [f [continuation/run-smoke! #(exercise! (launch "/tmp") token 2000)]]
      (is (= :live-tests-disabled (try (f) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e))))))))
  (let [opts (launch "/tmp")]
    (is (false? (:no-session-persistence opts)))
    (is (not (some #{"--no-session-persistence"} (claude/argv opts))))
    (is (not (str/includes? continuation/recall-prompt token)))))

(deftest separate-owned-children-close-before-resume-with-token-omitted
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (let [open claude/open! calls (atom [])]
        (with-redefs [claude/open!
                      (fn [opts]
                        (when (seq @calls)
                          (is (false? (fixture/fixture-alive? cwd)))
                          (is (nil? (:session-id opts)))
                          (is (= id (:resume opts))))
                        (swap! calls conj opts)
                        (open opts))]
          (let [r (exercise! (launch cwd) token 2000)
                prompts (mapv #(get-in (json/read-str %) ["message" "content"])
                              (str/split-lines (slurp (io/file cwd "seen.jsonl"))))]
            (is (= :completed (:status r)))
            (is (true? (:distinct-children? r)))
            (is (true? (:same-session? r)))
            (is (every? :root-success? (:turns r)))
            (is (= [id id] (mapv #(get-in % [:observed-init "session_id"]) (:turns r))))
            (is (every? #(= :unknown (:effective-generation-model %)) (:turns r)))
            (is (every? #(= {} (:reported-terminal-metadata %)) (:turns r)))
            (let [saved (edn/read-string (slurp (:diagnostic-file r)))]
              (is (= [:opened :result :closed :opened :result :closed]
                     (mapv :stage (remove #(= :side (:stage %)) (:trace saved)))))
              (is (= [0 1] (mapv :child-index (filter #(= :result (:stage %)) (:trace saved))))))
            (is (= 2 (count @calls)))
            (is (= [0 0] (mapv :turn-index (:turns r))))
            (is (every? :requested-id-matched? (:turns r)))
            (is (every? :token-ok? (:turns r)))
            (is (every? #(and (= :closed (:closed-phase %)) (false? (:child-alive? %))) (:turns r)))
            (is (= [(continuation/seed-prompt token) continuation/recall-prompt] prompts))))))))

(deftest first-timeout-prevents-resume-and-keeps-diagnostics
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc settings "turn_cases" [{"mode" "gated"}])]
      (let [r (exercise! (launch cwd) token 100) file (io/file (:diagnostic-file r))]
        (try
          (is (= :failed (:status r)))
          (is (false? (:resume-attempted? r)))
          (is (= 1 (count (:turns r))))
          (is (= :harness-timeout (get-in r [:turns 0 :error :kind])))
          (is (false? (get-in r [:turns 0 :child-alive?])))
          (is (.exists file))
          (finally (.delete file)))))))

(deftest matching-id-with-wrong-recall-is-a-failure-with-no-retry
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (let [open claude/open! calls (atom 0)]
        (with-redefs [claude/open! (fn [opts]
                                    (when (= 2 (swap! calls inc))
                                      (spit (io/file cwd "fixture.json")
                                            (json/write-str (assoc settings "turn_cases" [{"text" "wrong"}]))))
                                    (open opts))]
          (let [r (exercise! (launch cwd) token 2000) file (io/file (:diagnostic-file r))]
            (try
              (is (= :failed (:status r)))
              (is (= 2 @calls))
              (is (true? (get-in r [:turns 1 :requested-id-matched?])))
              (is (false? (get-in r [:turns 1 :token-ok?])))
              (is (false? (get-in r [:turns 1 :child-alive?])))
              (is (.exists file))
              (finally (.delete file)))))))))


(deftest launch-failure-preserves-evidence-and-prevents-resume
  (with-redefs [live/live-enabled? (constantly true)
                claude/open! (fn [& _] (throw (ex-info "Synthetic launch failure" {:kind :launch :reason :fixture}))) ]
    (let [r (exercise! (launch "/tmp") token 2000)]
      (is (= :failed (:status r)))
      (is (false? (:resume-attempted? r)))
      (is (= :launch (get-in r [:turns 0 :error :kind])))
      (is (= :not-opened (get-in r [:turns 0 :closed-phase])))
      (is (false? (get-in r [:turns 0 :child-alive?])))
      (is (.exists (io/file (:diagnostic-file r)))))))

(deftest reported-identical-pids-cannot-establish-distinct-owned-children
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (let [snapshot claude/snapshot]
        (with-redefs [claude/snapshot (fn [conn] (assoc (snapshot conn) :pid 12345))]
          (let [r (exercise! (launch cwd) token 2000)]
            (is (= :failed (:status r)))
            (is (true? (:same-session? r)))
            (is (every? :token-ok? (:turns r)))
            (is (false? (:distinct-children? r)))
            (is (= 2 (count (:turns r))))))))))

(deftest observation-overflow-stops-first-child-without-resume
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc settings "turn_cases" [{"mode" "gated"}])]
      (with-redefs [turn/next-message! (fn [& _] {:type :event :native {"type" "future_event"}})]
        ;; Reaching the 2048-entry trace limit takes 32 polling rounds of 20 ms
        ;; plus the copying; a slow macOS runner can spend over 2 s on it, so the
        ;; harness wait is longer here. The limit ends the turn, not the wait.
        (let [r (exercise! (launch cwd) token 10000)
              saved (edn/read-string (slurp (:diagnostic-file r)))]
          (is (= :failed (:status r)))
          (is (false? (:resume-attempted? r)))
          (is (= :trace-limit (get-in r [:turns 0 :error :reason])))
          (is (<= (count (:trace saved)) 2050))
          (is (false? (get-in r [:turns 0 :child-alive?]))))))))


(deftest requested-model-and-reported-metadata-remain-distinct
  (with-redefs [live/live-enabled? (constantly true)]
    (let [metadata {"usage" {"input_tokens" 5 "output_tokens" 3}
                    "modelUsage" {"reported-model" {"inputTokens" 5 "outputTokens" 3}}
                    "total_cost_usd" 0.125M}
          opts (-> settings
                   (assoc "init_metadata" {"model" "reported-model" "permissionMode" "dontAsk"
                                             "claude_code_version" "fixture-version"})
                   (assoc-in ["turn_cases" 0 "result_metadata"] metadata))]
      (fixture/with-fixture [cwd opts]
        (let [r (exercise! (assoc (launch cwd) :model "requested-model") token 2000)]
          (is (= :completed (:status r)))
          (is (every? #(= "requested-model" (get-in % [:requested-settings :model])) (:turns r)))
          (is (every? #(= "reported-model" (get-in % [:observed-init "model"])) (:turns r)))
          (is (every? #(= metadata (:reported-terminal-metadata %)) (:turns r)))
          (is (every? #(= :unknown (:effective-generation-model %)) (:turns r))))))))
