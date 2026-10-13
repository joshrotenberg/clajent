(ns clajent.continuation-live-harness-test
  (:require [clojure.test :refer :all]
            [clojure.data.json :as json]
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
(defn launch [cwd] (assoc (continuation/options cwd id) :binary peer/binary))

(deftest gate-and-persistence-intent
  (with-redefs [live/live-enabled? (constantly false)
                claude/open! (fn [_] (throw (AssertionError. "Must not launch")))]
    (doseq [f [continuation/run-smoke! #(continuation/exercise! (launch "/tmp") token 2000)]]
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
          (let [r (continuation/exercise! (launch cwd) token 2000)
                prompts (mapv #(get-in (json/read-str %) ["message" "content"])
                              (str/split-lines (slurp (io/file cwd "seen.jsonl"))))]
            (is (= :completed (:status r)))
            (is (true? (:distinct-children? r)))
            (is (= 2 (count @calls)))
            (is (= [0 0] (mapv :turn-index (:turns r))))
            (is (every? :requested-id-matched? (:turns r)))
            (is (every? :token-ok? (:turns r)))
            (is (every? #(and (= :closed (:closed-phase %)) (false? (:child-alive? %))) (:turns r)))
            (is (= [(continuation/seed-prompt token) continuation/recall-prompt] prompts))))))))

(deftest first-timeout-prevents-resume-and-keeps-diagnostics
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc settings "turn_cases" [{"mode" "gated"}])]
      (let [r (continuation/exercise! (launch cwd) token 100) file (io/file (:diagnostic-file r))]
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
          (let [r (continuation/exercise! (launch cwd) token 2000) file (io/file (:diagnostic-file r))]
            (try
              (is (= :failed (:status r)))
              (is (= 2 @calls))
              (is (true? (get-in r [:turns 1 :requested-id-matched?])))
              (is (false? (get-in r [:turns 1 :token-ok?])))
              (is (false? (get-in r [:turns 1 :child-alive?])))
              (is (.exists file))
              (finally (.delete file)))))))))
