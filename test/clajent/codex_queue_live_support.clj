(ns clajent.codex-queue-live-support
  "Gated idle owned queue probe: one submission and at most one selected start, no retry."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-steer-live-support :as waits]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-queue :as queue]
            [clajent.internal.codex-turn :as turn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def client (assoc-in managed/client ["capabilities" "experimentalApi"] true))
(defn thread-options [cwd]
  ;; Installed native peer rejected queue/add on an ephemeral toy thread.
  ;; This group explicitly permits native persistence for a fresh owned thread.
  (assoc (managed/thread-options cwd) :ephemeral false))
(defn prompt [marker]
  (str "Reply exactly " marker ". Do not use tools, read or modify files, access the network, or delegate."))
(defn- require-status! [r status reason]
  (when-not (= status (:status r))
    (throw (ex-info "Queue probe operation failed" (or (:error r) {:kind :protocol :reason reason})))))
(defn- drain! [conn trace]
  ;; Preserve unsolicited starts/completions and queue hints as local evidence.
  (dotimes [_ 64]
    (when-let [frame (connection/next-message! conn 0)] (swap! trace conj frame))))

(defn exercise! [options settings marker message-id timeout]
  (managed/require-live!)
  (let [conn (connection/open! options)
        report (atom {:provider :codex :status :failed :queued-start-attempted? false
                      :requested-ephemeral? (:ephemeral settings)})
        trace (atom []) active-op (atom nil) closed (atom nil) text (prompt marker)
        wait-ms (min timeout 10000)]
    (try
      (swap! report assoc :stage :initialize)
      (let [init (connection/initialize! conn client wait-ms)]
        (swap! trace conj init)
        (require-status! init :ok :initialize)
        (swap! report assoc :initialized? true :experimental-opt-in? (:experimental-api? (connection/snapshot conn))))
      (swap! report assoc :stage :thread-create)
      (let [created (waits/await! (:result (thread/start! conn settings)) wait-ms)]
        (swap! trace conj created)
        (require-status! created :created :thread-create)
        (let [ref (:thread created)]
          (swap! report assoc :thread-id (:id ref) :stage :queue-add)
          (drain! conn trace)
          (let [added (queue/add! conn ref message-id text)
                written (waits/await! (:written added) wait-ms)
                receipt (waits/await! (:result added) wait-ms)]
            (swap! trace into [written receipt])
            (swap! report assoc :add-written-status (:status written) :receipt-status (:status receipt)
                   :client-message-matched? (= message-id (get-in receipt [:native "result" "queuedSubmission" "clientUserMessageId"]))
                   :submission-id (:submission-id receipt))
            (require-status! written :written :queue-write)
            (require-status! receipt :queued :queue-receipt)
            (swap! report assoc :stage :queue-list-before)
            (drain! conn trace)
            (let [before (waits/await! (:result (queue/list! conn ref {:limit 10})) wait-ms)
                  submission (first (:submissions before))
                  listed? (and (= 1 (count (:submissions before))) (nil? (:next-cursor before))
                               (= (:submission-id receipt) (get submission "id"))
                               (= message-id (get submission "clientUserMessageId"))
                               (= 1 (count (get submission "input")))
                               (= "text" (get-in submission ["input" 0 "type"]))
                               (= text (get-in submission ["input" 0 "text"])))]
              (swap! trace conj before)
              (swap! report assoc :before-list-status (:status before) :listed-input-matched? (boolean listed?))
              (require-status! before :listed :queue-list-before)
              (when-not listed? (throw (ex-info "Queued input not present on complete page" {:kind :acceptance :reason :queue-before})))
              (swap! report assoc :stage :queue-start :queued-start-attempted? true)
              (let [op (turn/start-queued! conn ref {:submission-id (:submission-id receipt)})
                    _ (reset! active-op op)
                    written (waits/await! (:written op) wait-ms)
                    started (waits/await! (:started op) wait-ms)]
                (swap! trace into [written started])
                (swap! report assoc :start-written-status (:status written) :started-status (:status started)
                       :turn-id (:turn-id started))
                (require-status! written :written :queue-start-write)
                (require-status! started :started :queue-start)
                (swap! report assoc :stage :queued-turn)
                (let [r (managed/await-turn! op turn/next-message! timeout)
                      marker-ok? (= marker (str/trim (or (:text r) "")))
                      scoped? (and (= (:id ref) (get-in r [:thread :id])) (= (:turn-id started) (:turn-id r)))]
                  (swap! trace conj r)
                  (swap! report assoc :terminal-status (:status r) :terminal-scoped? scoped? :marker-ok? marker-ok?)
                  (require-status! r :completed :queued-terminal)
                  (when-not (and scoped? marker-ok?)
                    (throw (ex-info "Queued final answer failed" {:kind :acceptance :reason :queued-answer})))
                  (swap! report assoc :stage :queue-list-after)
                  (drain! conn trace)
                  (let [after (waits/await! (:result (queue/list! conn ref {:limit 10})) wait-ms)
                        removed? (and (empty? (:submissions after)) (nil? (:next-cursor after)))]
                    (swap! trace conj after)
                    (swap! report assoc :after-list-status (:status after) :observed-empty? removed?)
                    (require-status! after :listed :queue-list-after)
                    (when-not removed? (throw (ex-info "Queue was not empty after completion" {:kind :acceptance :reason :queue-after})))
                    (swap! report assoc :status :completed :stage :completed))))))))
      (catch Throwable t
        (when-let [op @active-op]
          (swap! trace conj {:turn-snapshot (turn/snapshot op)
                            :settled-result (when (realized? (:result op)) @(:result op))}))
        (swap! trace conj {:exception (.getName (class t)) :data (ex-data t)})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (connection/close! conn)
        (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (let [r (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed))]
      (if (and (= :completed (:status r)) (= :closed (:closed-phase r)) (false? (:child-alive? r))) r
          (let [file (io/file "work/live-runs" (str "codex-queue-" (java.util.UUID/randomUUID) ".edn"))]
            (.mkdirs (.getParentFile file))
            (spit file (pr-str {:report r :trace @trace :closed @closed}))
            (assoc r :status :failed :diagnostic-file (.getCanonicalPath file)))))))

(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-codex-queue-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir) marker (str "CLAJENT_QUEUE_" (java.util.UUID/randomUUID))
        message-id (str "clajent-queue-" (java.util.UUID/randomUUID))]
    (try
      (assoc (exercise! (managed/codex-options cwd) (thread-options cwd) marker message-id 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
