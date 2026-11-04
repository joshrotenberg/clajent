(ns clajent.kernel.events-test
  (:require
   [clajent.kernel.core :as core]
   [clajent.kernel.events :as events]
   [clajent.kernel.test-support :as ts]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :each ts/with-kernel)

(defn- noise! [n] (dotimes [i n] (events/publish! {:event :test/noise :i i})))

(defn- drain [sub] (vec (take-while some? (repeatedly #(events/take! sub 50)))))

(deftest seq-is-total-and-folds-into-the-view
  (let [start (events/current-seq)
        e (events/publish! {:event :session/created :session/id "s1"
                            :session {:provider :claude :cwd "/w" :title "t"}})]
    (is (= (inc start) (:seq e)))
    (is (pos? (:ts e)))
    (is (= :opening (get-in (events/view) [:sessions "s1" :status])))))

(deftest native-frames-are-buffered-not-journaled
  (let [journal (str (ts/temp-dir) "/j.edn")]
    (core/reset-state!)
    (ts/start-kernel! :journal journal)
    (events/publish! {:event :session/native :session/id "s1" :turn/id "t1" :provider :claude :queue :root :frame {"type" "x"}})
    (events/publish! {:event :session/closed :session/id "s1"})
    (let [lines (slurp journal)]
      (is (not (str/includes? lines ":session/native")))
      (is (str/includes? lines ":session/closed")))
    (is (= 1 (count (ts/events-of :kinds #{:session/native}))))))

(deftest oversized-frames-are-omitted
  (let [e (events/publish! {:event :session/native :session/id "s1" :turn/id "t1" :provider :claude :queue :side
                            :frame {"big" (apply str (repeat 300000 "a"))}})]
    (is (nil? (:frame e)))
    (is (= :frame-limit (get-in e [:omitted :reason])))))

(deftest subscribe-resumes-or-snapshots
  (noise! 5)
  (let [n (events/current-seq)]
    (testing "since a buffered seq: exactly the events after it"
      (let [{:keys [resumed?] :as sub} (events/subscribe! :a :since (- n 2))]
        (is resumed?)
        (is (= [(dec n) n] (map :seq (drain sub))))))
    (testing "no since: a snapshot first"
      (let [sub (events/subscribe! :b)]
        (is (= :kernel/snapshot (:event (first (drain sub)))))))))

(deftest a-slow-subscriber-catches-up-without-gaps
  (let [start (events/current-seq)
        sub (events/subscribe! :slow :since start)]
    (noise! 1500)
    (let [got (drain sub)]
      (is (= (range (inc start) (+ start 1501)) (map :seq got)))
      (is (not-any? #(= :kernel/snapshot (:event %)) got)))))

(deftest a-subscriber-past-the-buffer-gets-a-lost-snapshot
  (let [start (events/current-seq)
        sub (events/subscribe! :slower :since start)]
    (noise! (+ events/buffer-limit 2000))
    (let [got (drain sub)
          snap (first (filter #(= :kernel/snapshot (:event %)) got))]
      (is (some? snap))
      (is (= (dec (inc (+ start events/queue-limit))) (:after (:lost snap))))
      (is (= (events/current-seq) (:seq snap))))))

(deftest paged-reads
  (noise! 10)
  (let [n (events/current-seq)
        page (events/read-page (- n 10) 4)]
    (is (= 4 (count (:events page))))
    (is (:has-more page))
    (is (= (- n 6) (:seq page)))
    (is (nil? (:lost page)))))

(deftest compaction-and-replay
  (let [journal (str (ts/temp-dir) "/j.edn")]
    (core/reset-state!)
    (ts/start-kernel! :journal journal)
    (events/publish! {:event :session/created :session/id "s1" :session {:provider :claude :cwd "/w" :title "t"}})
    (events/publish! {:event :session/closed :session/id "s1"})
    (let [seq-before (events/current-seq)
          view-before (events/view)]
      (is (pos? (events/compact!)))
      (is (= 1 (count (str/split-lines (slurp journal)))))
      (testing "a restart replays the checkpoint: same view, seq continues"
        (core/reset-state!)
        (ts/start-kernel! :journal journal)
        (is (= (get-in view-before [:sessions "s1"]) (get-in (events/view) [:sessions "s1"])))
        (is (< seq-before (events/current-seq)))))
    (is (.exists (io/file journal)))))
