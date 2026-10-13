(ns clajent.codex-queue-mutation-support
  "Gated interrupted-thread queue mutations; one root start, three inputs, no retry."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-queue-live-support :as plan]
            [clajent.codex-steer-live-support :as waits]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-queue :as queue]
            [clojure.java.io :as io])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))
(defn- check! [ok reason]
  (when-not ok (throw (ex-info "Queue mutation acceptance failed" {:kind :acceptance :reason reason}))))
(defn- status! [r expected]
  (when-not (= expected (:status r))
    (throw (ex-info "Queue mutation operation failed" (or (:error r) {:kind :protocol})))))
(defn- watch! [conn owner ref first-id trace report]
  (dotimes [_ 64]
    (when-let [frame (connection/next-message! conn 0 owner)]
      (check! (< (count @trace) 2048) :observation-limit)
      (swap! trace conj frame)
      (let [p (:params frame) method (:method frame)
            id (if (#{"turn/started" "turn/completed"} method) (get-in p ["turn" "id"]) (get p "turnId"))]
        (when (and (= :notification (:type frame)) (= (:id ref) (get p "threadId"))
                   (or (= method "turn/started") (some? id)) (not= first-id id))
          (swap! report assoc :unexpected-turn-observed? true :unexpected-turn-id id)
          (throw (ex-info "Unexpected turn during pending queue mutations" {:kind :acceptance :reason :unexpected-turn})))))))
(defn- await-observed! [value conn owner ref first-id trace report timeout]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (watch! conn owner ref first-id trace report)
      (let [r (deref value 10 ::waiting)]
        (cond (not= ::waiting r) (do (swap! trace conj r)
                                    (watch! conn owner ref first-id trace report) r)
              (>= (System/nanoTime) deadline) (throw (ex-info "Queue mutation wait expired" {:kind :harness-timeout}))
              :else (recur))))))
(defn- listed! [r expected]
  (status! r :listed)
  ;; Compare the supported text fields; retain unknown native metadata in the trace.
  (check! (and (nil? (:next-cursor r))
               (= expected (mapv (fn [item]
                                   [(get item "id") (get item "clientUserMessageId")
                                    (get-in item ["input" 0 "text"])]) (:submissions r)))
               (every? #(and (= 1 (count (get % "input")))
                             (= "text" (get-in % ["input" 0 "type"]))) (:submissions r))) :listed-state))

(defn exercise! [options settings nonce timeout]
  (managed/require-live!)
  (let [conn (connection/open! options) owner (Object.) claimed? (atom false)
        active-op (atom nil) closed (atom nil) trace (atom [])
        report (atom {:provider :codex :status :failed :unexpected-turn-observed? false
                      :requested-ephemeral? (:ephemeral settings)})
        wait-ms (min timeout 10000)]
    (try
      (swap! report assoc :stage :initialize)
      (let [init (connection/initialize! conn plan/client wait-ms)
            created (waits/await! (:result (thread/start! conn settings)) wait-ms)]
        (swap! trace into [init created]) (status! init :ok) (status! created :created)
        (let [ref (:thread created) op (turn/start! conn ref waits/generation-prompt)
              _ (reset! active-op op)
              started (waits/await! (:started op) wait-ms)]
          (swap! trace conj started) (status! started :started)
          (swap! report assoc :thread-id (:id ref) :first-turn-id (:turn-id started) :stage :active-partial)
          (let [active (waits/await-active! op timeout)
                _ (swap! trace conj active)
                _ (swap! report assoc :partial-observed? true :stage :interrupt)
                control (turn/interrupt! conn op)
                written (waits/await! (:written control) wait-ms)
                ack (waits/await! (:result control) wait-ms)]
            (swap! trace into [written ack]) (status! written :written) (status! ack :acknowledged)
            (check! (= (:turn-id active) (:turn-id ack)) :interrupt-target)
            (swap! report assoc :control-status (:status ack) :stage :interrupted-terminal)
            (let [terminal (managed/await-turn! op turn/next-message! timeout)]
              (swap! trace conj terminal)
              (swap! report assoc :interrupt-terminal-status (:status terminal))
              (check! (and (= :interrupted (:status terminal))
                           (= "interrupted" (get-in terminal [:native :terminal "status"]))
                           (= (:id ref) (get-in terminal [:thread :id]))
                           (= (:turn-id active) (:turn-id terminal))) :interrupt-terminal))
            ;; The root result is published after releasing its message lease.
            (connection/claim-messages! conn owner) (reset! claimed? true)
            (let [await! #(await-observed! % conn owner ref (:turn-id active) trace report wait-ms)
                  observe! #(watch! conn owner ref (:turn-id active) trace report)
                  page! #(await! (:result (queue/list! conn ref {:limit 10})))
                  texts (mapv #(plan/prompt (str nonce "_" %)) (range 3))
                  clients (mapv #(str nonce "-client-" %) (range 3))]
              (observe!)
              (swap! report assoc :stage :queue-add)
              (let [receipts (mapv (fn [client text]
                                     (observe!)
                                     (let [add (queue/add! conn ref client text)
                                           written (await! (:written add)) r (await! (:result add))]
                                       (status! written :written) (status! r :queued) r)) clients texts)
                    ids (mapv :submission-id receipts)
                    expected (mapv vector ids clients texts)
                    replacement (plan/prompt (str nonce "_REVISED"))]
                (check! (= 3 (count (set ids))) :distinct-submissions)
                (swap! report assoc :submission-ids ids :stage :list-initial)
                (listed! (page!) expected)
                (swap! report assoc :initial-list-matched? true :stage :update)
                (observe!)
                (let [r (await! (:result (queue/update! conn ref (ids 1) replacement)))]
                  (swap! report assoc :update-status (:status r)) (status! r :updated))
                (swap! report assoc :stage :list-updated)
                (let [updated (assoc-in expected [1 2] replacement)
                      reordered (mapv updated [2 0 1])]
                  (listed! (page!) updated)
                  (swap! report assoc :updated-list-matched? true :stage :reorder)
                  (observe!)
                  (let [r (await! (:result (queue/reorder! conn ref (mapv first reordered))))]
                    (swap! report assoc :reorder-status (:status r)) (status! r :acknowledged))
                  (swap! report assoc :stage :list-reordered)
                  (listed! (page!) reordered)
                  (swap! report assoc :reordered-list-matched? true :stage :delete)
                  (doseq [id ids]
                    (observe!)
                    (let [r (await! (:result (queue/delete! conn ref id)))]
                      (status! r :acknowledged) (check! (true? (:deleted? r)) :delete-receipt)
                      (swap! report update :deleted-count (fnil inc 0))))
                  (swap! report assoc :stage :list-empty)
                  (listed! (page!) [])
                  ;; Bounded observation after empty listing; no permanent inactivity claim.
                  (let [deadline (+ (System/nanoTime) 200000000)]
                    (loop [] (observe!) (when (< (System/nanoTime) deadline) (Thread/sleep 5) (recur))))
                  (swap! report assoc :observed-empty? true :status :completed :stage :completed)))))))
      (catch Throwable t
        (when-let [op @active-op]
          (swap! trace conj {:turn-snapshot (turn/snapshot op)
                            :settled-result (when (realized? (:result op)) @(:result op))}))
        (swap! trace conj {:exception (.getName (class t)) :data (ex-data t)})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (when @claimed? (connection/release-messages! conn owner))
        (connection/close! conn)
        (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (let [r (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed))
          r (if (and (= :closed (:closed-phase r)) (false? (:child-alive? r))) r (assoc r :status :failed))
          file (io/file "work/live-runs" (str "codex-queue-mutation-" (java.util.UUID/randomUUID) ".edn"))]
      (.mkdirs (.getParentFile file))
      (spit file (pr-str {:report r :trace @trace :closed @closed}))
      (assoc r :diagnostic-file (.getCanonicalPath file)))))
(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-codex-queue-mutation-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir)]
    (try
      (assoc (exercise! (managed/codex-options cwd) (plan/thread-options cwd)
                        (str "CLAJENT_QUEUE_MUTATION_" (java.util.UUID/randomUUID)) 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
