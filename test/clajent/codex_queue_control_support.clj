(ns clajent.codex-queue-control-support
  "Gated mid-turn queue/interrupt/selected-start probe; two starts, one interrupt, no retry."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-queue-live-support :as queued]
            [clajent.codex-steer-live-support :as waits]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-queue :as queue]
            [clajent.internal.codex-turn :as turn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- check! [ok reason]
  (when-not ok (throw (ex-info "Mid-turn queue acceptance failed" {:kind :acceptance :reason reason}))))
(defn- status! [r expected reason]
  (when-not (= expected (:status r))
    (throw (ex-info "Mid-turn queue operation failed" (or (:error r) {:kind :protocol :reason reason})))))
(defn- drain! [op trace]
  (dotimes [_ 64]
    (when-let [frame (turn/next-message! op 0)] (swap! trace conj frame))))
(defn- root! [op trace timeout active?]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (drain! op trace)
      (let [s (turn/snapshot op)]
        (cond
          (realized? (:result op))
          (if active?
            (throw (ex-info "Turn finished before queue control" {:kind :not-exercised :reason :turn-already-finished}))
            @(:result op))
          (and active? (= :running (:phase s)) (seq (:turn-id s)) (seq (:text-preview s))) s
          (>= (System/nanoTime) deadline)
          (throw (ex-info "Mid-turn queue wait expired" {:kind :harness-timeout}))
          :else (do (Thread/sleep 5) (recur)))))))
(defn- pending! [conn ref receipt message-id text trace wait-ms]
  (let [page (waits/await! (:result (queue/list! conn ref {:limit 10})) wait-ms)
        item (first (:submissions page))]
    (swap! trace conj page)
    (status! page :listed :queue-list)
    (check! (and (= 1 (count (:submissions page))) (nil? (:next-cursor page))
                 (= (:submission-id receipt) (get item "id"))
                 (= message-id (get item "clientUserMessageId"))
                 (= 1 (count (get item "input")))
                 (= "text" (get-in item ["input" 0 "type"]))
                 (= text (get-in item ["input" 0 "text"]))) :pending-input)
    page))

(defn exercise! [options settings marker message-id timeout]
  (managed/require-live!)
  (let [conn (connection/open! options) trace (atom []) active-op (atom nil) closed (atom nil)
        report (atom {:provider :codex :status :failed :queued-start-attempted? false
                      :interrupt-attempted? false :requested-ephemeral? (:ephemeral settings)})
        wait-ms (min timeout 10000) text (queued/prompt marker)]
    (try
      (swap! report assoc :stage :initialize)
      (let [init (connection/initialize! conn queued/client wait-ms)]
        (swap! trace conj init) (status! init :ok :initialize)
        (swap! report assoc :initialized? true))
      (swap! report assoc :stage :thread-create)
      (let [created (waits/await! (:result (thread/start! conn settings)) wait-ms)]
        (swap! trace conj created) (status! created :created :thread-create)
        (let [ref (:thread created) op (turn/start! conn ref waits/generation-prompt)
              _ (reset! active-op op)
              started (waits/await! (:started op) wait-ms)]
          (swap! trace conj started) (status! started :started :first-start)
          (swap! report assoc :thread-id (:id ref) :stage :active-partial :first-turn-id (:turn-id started))
          (let [active (root! op trace timeout true)]
            (swap! trace conj active)
            (swap! report assoc :partial-observed? true :stage :queue-add)
            (let [add (queue/add! conn ref message-id text)
                  written (waits/await! (:written add) wait-ms)
                  receipt (waits/await! (:result add) wait-ms)]
              (swap! trace into [written receipt])
              (swap! report assoc :receipt-status (:status receipt) :submission-id (:submission-id receipt))
              (status! written :written :queue-write) (status! receipt :queued :queue-receipt)
              (check! (= message-id (get-in receipt [:native "result" "queuedSubmission" "clientUserMessageId"])) :receipt-client)
              (swap! report assoc :stage :queue-list-active)
              (pending! conn ref receipt message-id text trace wait-ms)
              ;; A completed first root cannot establish the mid-turn interruption path.
              (check! (not (realized? (:result op))) :first-turn-still-active)
              (swap! report assoc :listed-while-active? true :stage :interrupt :interrupt-attempted? true)
              (let [control (turn/interrupt! conn op)
                    written (waits/await! (:written control) wait-ms)
                    ack (waits/await! (:result control) wait-ms)]
                (swap! trace into [written ack])
                (swap! report assoc :control-status (:status ack) :control-request-id (:request-id ack))
                (status! written :written :interrupt-write) (status! ack :acknowledged :interrupt-ack)
                (check! (= (:turn-id active) (:turn-id ack)) :interrupt-target))
              (swap! report assoc :stage :interrupted-terminal)
              (let [r (root! op trace timeout false)]
                (swap! trace conj r)
                (swap! report assoc :interrupt-terminal-status (:status r)
                       :interrupt-native-status (get-in r [:native :terminal "status"]))
                (check! (and (= :interrupted (:status r))
                             (= "interrupted" (get-in r [:native :terminal "status"]))
                             (= (:id ref) (get-in r [:thread :id]))
                             (= (:turn-id active) (:turn-id r))) :interrupt-terminal))
              (swap! report assoc :stage :queue-list-interrupted)
              (pending! conn ref receipt message-id text trace wait-ms)
              (swap! report assoc :remained-after-interrupt? true :stage :selected-start :queued-start-attempted? true)
              (let [next-op (turn/start-queued! conn ref {:submission-id (:submission-id receipt)})
                    _ (reset! active-op next-op)
                    written (waits/await! (:written next-op) wait-ms)
                    started (waits/await! (:started next-op) wait-ms)]
                (swap! trace into [written started])
                (status! written :written :selected-write) (status! started :started :selected-start)
                (swap! report assoc :queued-turn-id (:turn-id started) :stage :queued-terminal)
                (let [r (root! next-op trace timeout false)
                      marker-ok? (= marker (str/trim (or (:text r) "")))]
                  (swap! trace conj r)
                  (swap! report assoc :queued-terminal-status (:status r) :marker-ok? marker-ok?)
                  (check! (and (= :completed (:status r))
                               (= "completed" (get-in r [:native :terminal "status"])) marker-ok?
                               (= (:id ref) (get-in r [:thread :id]))
                               (seq (:turn-id r)) (= (:turn-id started) (:turn-id r))
                               (not= (:turn-id active) (:turn-id r))) :queued-answer))
                (swap! report assoc :stage :queue-list-after)
                (let [after (waits/await! (:result (queue/list! conn ref {:limit 10})) wait-ms)]
                  (swap! trace conj after) (status! after :listed :queue-list-after)
                  (check! (and (empty? (:submissions after)) (nil? (:next-cursor after))) :queue-after)
                  (swap! report assoc :observed-empty? true :stage :completed :status :completed)))))))
      (catch Throwable t
        (when-let [op @active-op]
          (drain! op trace)
          (swap! trace conj {:turn-snapshot (turn/snapshot op)
                            :settled-result (when (realized? (:result op)) @(:result op))}))
        (swap! trace conj {:exception (.getName (class t)) :data (ex-data t)})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (connection/close! conn)
        (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (let [r (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed))
          r (if (and (= :closed (:closed-phase r)) (false? (:child-alive? r))) r (assoc r :status :failed))
          file (io/file "work/live-runs" (str "codex-queue-control-" (java.util.UUID/randomUUID) ".edn"))]
      ;; Keep every stage, including successful native runs, in ignored local evidence.
      (.mkdirs (.getParentFile file))
      (spit file (pr-str {:report r :trace @trace :closed @closed}))
      (assoc r :diagnostic-file (.getCanonicalPath file)))))

(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-codex-queue-control-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir)]
    (try
      (assoc (exercise! (managed/codex-options cwd) (queued/thread-options cwd)
                        (str "CLAJENT_QUEUE_CONTROL_" (java.util.UUID/randomUUID))
                        (str "clajent-queue-control-" (java.util.UUID/randomUUID)) 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
