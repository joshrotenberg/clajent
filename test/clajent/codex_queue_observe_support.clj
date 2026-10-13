(ns clajent.codex-queue-observe-support
  "Gated automatic queue-turn observation on a fresh owned thread; no turn-start RPC."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-queue-live-support :as plan]
            [clajent.codex-steer-live-support :as waits]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-queue :as queue]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- require-status! [r expected]
  (when-not (= expected (:status r))
    (throw (ex-info "Queue observation request failed" (or (:error r) {:kind :protocol})))))

(defn- observe [s thread-id frame]
  (let [p (:params frame) method (:method frame) id (get-in p ["turn" "id"])]
    (if-not (and (= :notification (:type frame)) (= thread-id (get p "threadId"))) s
      (case method
        "turn/started"
        (do
          (when-not (and (string? id) (not (str/blank? id)) (= "inProgress" (get-in p ["turn" "status"])))
            (throw (ex-info "Invalid unsolicited turn start" {:kind :protocol :reason :observed-start})))
          (when (and (:turn-id s) (not= id (:turn-id s)))
            (throw (ex-info "Multiple automatic turns on fresh thread" {:kind :protocol :reason :ambiguous-turn})))
          (assoc s :turn-id id :automatic-start-observed? true))
        "item/completed"
        (if (and (:turn-id s) (= (:turn-id s) (get p "turnId"))
                 (= "agentMessage" (get-in p ["item" "type"]))
                 (= "final_answer" (get-in p ["item" "phase"])))
          (assoc s :final-text (get-in p ["item" "text"])) s)
        "turn/completed"
        (do
          (when-not (:turn-id s)
            (throw (ex-info "Terminal without observed automatic start" {:kind :protocol :reason :terminal-before-start})))
          (if (= (:turn-id s) id)
            (let [item (last (filter #(and (= "agentMessage" (get % "type"))
                                          (= "final_answer" (get % "phase"))) (get-in p ["turn" "items"])))]
              (assoc s :terminal (get p "turn") :terminal-status (get-in p ["turn" "status"])
                     :final-text (or (get item "text") (:final-text s)))) s))
        s))))

(defn- await-observed! [conn owner ref timeout trace report]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop [s {} n 0]
      (when (or (>= (System/nanoTime) deadline) (>= n 2048))
        (throw (ex-info "Automatic queue turn observation expired" {:kind :harness-timeout :reason :observed-turn})))
      (if-let [frame (connection/next-message! conn 20 owner)]
        (do
          (swap! trace conj frame)
          (let [s (observe s (:id ref) frame)]
            (swap! report merge (select-keys s [:turn-id :automatic-start-observed? :terminal-status]))
            (if (:terminal s) s (recur s (inc n)))))
        (if (:closed? (connection/snapshot conn))
          (throw (ex-info "Connection closed before automatic terminal" {:kind :transport :reason :closed}))
          (recur s n))))))

(defn exercise! [options settings marker message-id timeout]
  (managed/require-live!)
  (let [conn (connection/open! options) owner (Object.) claimed? (atom false)
        report (atom {:provider :codex :status :failed :explicit-start-sent? false})
        trace (atom []) closed (atom nil) wait-ms (min timeout 10000)]
    (try
      (let [init (connection/initialize! conn plan/client wait-ms)
            created (waits/await! (:result (thread/start! conn settings)) wait-ms)]
        (swap! trace into [init created])
        (require-status! init :ok) (require-status! created :created)
        (let [ref (:thread created)]
          (swap! report assoc :thread-id (:id ref) :requested-ephemeral? (:ephemeral settings))
          (connection/claim-messages! conn owner) (reset! claimed? true)
          ;; Clear only pre-submission context; a fresh thread must have no turn yet.
          (dotimes [_ 64]
            (when-let [frame (connection/next-message! conn 0 owner)]
              (swap! trace conj frame)
              (when (and (= "turn/started" (:method frame)) (= (:id ref) (get-in frame [:params "threadId"])))
                (throw (ex-info "Preexisting turn on fresh thread" {:kind :protocol :reason :preexisting-turn})))))
          (let [op (queue/add! conn ref message-id (plan/prompt marker))
                written (waits/await! (:written op) wait-ms)
                receipt (waits/await! (:result op) wait-ms)]
            (swap! trace into [written receipt])
            (swap! report assoc :receipt-status (:status receipt) :submission-id (:submission-id receipt))
            (require-status! written :written) (require-status! receipt :queued)
            (let [observed (await-observed! conn owner ref timeout trace report)
                  marker-ok? (and (string? (:final-text observed)) (= marker (str/trim (:final-text observed))))]
              (swap! report assoc :marker-ok? marker-ok?)
              (when-not (and (= "completed" (:terminal-status observed)) marker-ok?)
                (throw (ex-info "Automatic turn did not complete the queued marker" {:kind :acceptance :reason :observed-answer})))
              (let [page (waits/await! (:result (queue/list! conn ref {:limit 10})) wait-ms)]
                (swap! trace conj page) (require-status! page :listed)
                (swap! report assoc :observed-empty? (and (empty? (:submissions page)) (nil? (:next-cursor page))))
                (when-not (:observed-empty? @report)
                  (throw (ex-info "Queue not empty after automatic completion" {:kind :acceptance :reason :queue-after})))
                (swap! report assoc :status :completed))))))
      (catch Throwable t (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (when @claimed? (connection/release-messages! conn owner))
        (connection/close! conn)
        (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (let [r (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed))
          r (if (and (= :closed (:closed-phase r)) (false? (:child-alive? r))) r (assoc r :status :failed))
          file (io/file "work/live-runs" (str "codex-queue-observe-" (java.util.UUID/randomUUID) ".edn"))]
      (.mkdirs (.getParentFile file))
      ;; Purposeful diagnostic retains raw observations even on success, locally only.
      (spit file (pr-str {:report r :trace @trace :closed @closed}))
      (assoc r :trace-file (.getCanonicalPath file)))))

(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-queue-observe-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir)]
    (try
      (assoc (exercise! (managed/codex-options cwd) (plan/thread-options cwd)
                        (str "CLAJENT_AUTO_QUEUE_" (java.util.UUID/randomUUID))
                        (str "clajent-observe-" (java.util.UUID/randomUUID)) 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
