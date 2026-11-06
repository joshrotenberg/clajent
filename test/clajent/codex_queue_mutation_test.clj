(ns clajent.codex-queue-mutation-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clajent.live-support :as live]
            [clajent.codex-queue-live-support :as plan]
            [clajent.codex-queue-mutation-support :as mutation]
            [clajent.process-test :as fixture]
            [clajent.codex-connection-test :as peer]
            [clajent.internal.codex-connection :as connection]))
(def settings {"turn_cases" [{"mode" "controlled"}]
               "control_cases" [{"complete_after_ack" true}]})
(defn exercise! [cwd]
  (mutation/exercise! {:binary peer/binary :cwd cwd} (plan/thread-options cwd) "MUTATION_FIXTURE" 1000))
(defn wire-methods [cwd] (mapv #(get % "method") (peer/seen cwd)))
(defn cleanup! [r] (.delete (io/file (:diagnostic-file r))))
(deftest exact-gate
  (with-redefs [live/live-enabled? (constantly false)
                connection/open! (fn [_] (throw (AssertionError. "Must not launch")))]
    (doseq [f [mutation/run-smoke! #(exercise! "/tmp")]]
      (is (= :live-tests-disabled (try (f) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))))))
(deftest separate-receipts-and-fresh-listed-effects
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd settings]
      (let [r (exercise! cwd) wire (peer/seen cwd) ids (:submission-ids r)]
        (try
          (is (= :completed (:status r)))
          (doseq [k [:initial-list-matched? :updated-list-matched? :reordered-list-matched? :observed-empty?]]
            (is (true? (get r k)) k))
          (is (= 3 (:deleted-count r)))
          (is (= ["initialize" "initialized" "thread/start" "turn/start" "turn/interrupt"
                  "thread/queue/add" "thread/queue/add" "thread/queue/add" "thread/queue/list"
                  "thread/queue/update" "thread/queue/list" "thread/queue/reorder" "thread/queue/list"
                  "thread/queue/delete" "thread/queue/delete" "thread/queue/delete" "thread/queue/list"] (wire-methods cwd)))
          (is (= [(ids 2) (ids 0) (ids 1)]
                 (get-in (first (filter #(= "thread/queue/reorder" (get % "method")) wire)) ["params" "queuedSubmissionIds"])))
          (is (false? (:unexpected-turn-observed? r)))
          (is (false? (:child-alive? r)))
          (finally (cleanup! r)))))))
(deftest failed-stage-halts-further-mutations
  (with-redefs [live/live-enabled? (constantly true)]
    (doseq [[config stage forbidden] [[(assoc-in settings ["control_cases" 0 "terminal_status"] "completed") :interrupted-terminal "thread/queue/add"]
                                     [(assoc settings "queue_update_cases" [{"mode" "rpc-error"}]) :update "thread/queue/reorder"]
                                     [(assoc settings "queue_list_cases" [{} {"reply" {"data" [] "nextCursor" nil}}]) :list-updated "thread/queue/reorder"]
                                     [(assoc settings "queue_reorder_cases" [{"mode" "rpc-error"}]) :reorder "thread/queue/delete"]
                                     [(assoc settings "queue_list_cases" [{} {} {"reply" {"data" [] "nextCursor" nil}}]) :list-reordered "thread/queue/delete"]
                                     [(assoc settings "queue_delete_cases" [{"reply" {"deleted" false}}]) :delete nil]]]
      (fixture/with-fixture [cwd config]
        (let [r (exercise! cwd) seen (wire-methods cwd)]
          (try
            (is (= :failed (:status r)))
            (is (= stage (:stage r)))
            (when forbidden (is (not-any? #{forbidden} seen)))
            (is (= 1 (count (filter #{"turn/start"} seen))))
            (is (not-any? #{"thread/queue/start" "turn/steer"} seen))
            (when (= stage :delete) (is (= 1 (count (filter #{"thread/queue/delete"} seen)))))
            (is (false? (:child-alive? r)))
            (finally (cleanup! r))))))))
(deftest unsolicited-new-turn-fails-without-additional-input-or-fallback
  (with-redefs [live/live-enabled? (constantly true)]
    (fixture/with-fixture [cwd (assoc settings "queue_cases" [{"mode" "auto-complete" "text" "unexpected"}])]
      (let [r (exercise! cwd) seen (wire-methods cwd)]
        (try
          (is (= :failed (:status r)))
          (is (= :unexpected-turn (get-in r [:error :reason])))
          (is (true? (:unexpected-turn-observed? r)))
          ;; Notifications can race completed RPC replies; never assume zero extra
          ;; admission before observing a start, but retain the three-input bound.
          (is (<= 1 (count (filter #{"thread/queue/add"} seen)) 3))
          (is (not-any? #{"thread/queue/update" "thread/queue/start" "turn/steer"} seen))
          (is (false? (:child-alive? r)))
          (finally (cleanup! r)))))))
