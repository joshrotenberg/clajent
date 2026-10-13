(ns clajent.codex-queue-selection-support
  "Gated non-head selection plus one automatic tail: two explicit starts, two inputs, no retry."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.codex-queue-live-support :as plan]
            [clajent.codex-steer-live-support :as waits]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-queue :as queue]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))
(defn- check! [ok reason]
  (when-not ok (throw (ex-info "Queue selection acceptance failed" {:kind :acceptance :reason reason}))))
(defn- status! [r expected]
  (when-not (= expected (:status r))
    (throw (ex-info "Queue selection operation failed" (or (:error r) {:kind :protocol})))))
(defn- observe! [state ref excluded frame source]
  (let [p (:params frame) method (:method frame)
        id (if (#{"turn/started" "turn/completed"} method) (get-in p ["turn" "id"]) (get p "turnId"))]
    (when (and (= :notification (:type frame)) (= (:id ref) (get p "threadId"))
               (not (contains? excluded id)))
      (case method
        "turn/started"
        (do (check! (and (string? id) (not (str/blank? id)) (= "inProgress" (get-in p ["turn" "status"]))) :automatic-start)
            (check! (or (nil? (:turn-id @state)) (= id (:turn-id @state))) :extra-turn)
            (swap! state assoc :turn-id id :start-source source))
        "item/completed"
        (when (and (:turn-id @state) (= id (:turn-id @state))
                   (= "agentMessage" (get-in p ["item" "type"]))
                   (= "final_answer" (get-in p ["item" "phase"])))
          (swap! state assoc :text (get-in p ["item" "text"])))
        "turn/completed"
        ;; Unrelated terminals cannot bind identity; a missing start never passes.
        (when (and (:turn-id @state) (= id (:turn-id @state)))
          (let [terminal (get p "turn")
                final (last (filter #(and (= "agentMessage" (get % "type"))
                                          (= "final_answer" (get % "phase"))) (get terminal "items")))]
            (swap! state assoc :terminal terminal :text (or (get final "text") (:text @state)))))
        nil))))
(defn exercise! [options settings nonce timeout]
  (managed/require-live!)
  (let [conn (connection/open! options) owner (Object.) claimed? (atom false)
        trace (atom []) closed (atom nil) active-op (atom nil)
        report (atom {:provider :codex :status :failed :requested-ephemeral? (:ephemeral settings)})
        wait-ms (min timeout 10000)]
    (try
      (swap! report assoc :stage :initialize)
      (let [init (connection/initialize! conn plan/client wait-ms)
            _ (swap! trace conj init) _ (status! init :ok)
            created (waits/await! (:result (thread/start! conn settings)) wait-ms)
            _ (swap! trace conj created) _ (status! created :created)
            ref (:thread created) first-op (turn/start! conn ref waits/generation-prompt)
            _ (reset! active-op first-op)
            started (waits/await! (:started first-op) wait-ms)]
        (swap! trace conj started) (status! started :started)
        (swap! report assoc :thread-id (:id ref) :first-turn-id (:turn-id started) :stage :active-partial)
        (let [active (waits/await-active! first-op timeout)
              _ (swap! trace conj active)
              _ (swap! report assoc :partial-observed? true :stage :interrupt)
              control (turn/interrupt! conn first-op)
              written (waits/await! (:written control) wait-ms)
              ack (waits/await! (:result control) wait-ms)]
          (swap! trace into [written ack]) (status! written :written) (status! ack :acknowledged)
          (check! (= (:turn-id active) (:turn-id ack)) :interrupt-target)
          (swap! report assoc :stage :interrupted-terminal)
          (let [r (managed/await-turn! first-op turn/next-message! timeout)]
            (swap! trace conj r)
            (check! (and (= :interrupted (:status r)) (= "interrupted" (get-in r [:native :terminal "status"]))
                         (= (:id ref) (get-in r [:thread :id])) (= (:turn-id active) (:turn-id r))) :interrupt-terminal)
            (swap! report assoc :interrupt-terminal-status (:status r)))
          (connection/claim-messages! conn owner) (reset! claimed? true)
          (let [drain-before! (fn []
                                (dotimes [_ 64]
                                  (when-let [frame (connection/next-message! conn 0 owner)]
                                    (swap! trace conj frame)
                                    (check! (not (and (= "turn/started" (:method frame))
                                                     (= (:id ref) (get-in frame [:params "threadId"]))
                                                     (not= (:turn-id active) (get-in frame [:params "turn" "id"])))) :premature-start))))
                markers [(str nonce "_FIRST") (str nonce "_SECOND")]
                clients [(str nonce "-first") (str nonce "-second")]
                texts (mapv plan/prompt markers)]
            (drain-before!) (swap! report assoc :stage :queue-add)
            (let [receipts (mapv (fn [client text]
                                   (drain-before!)
                                   (let [add (queue/add! conn ref client text)
                                         written (waits/await! (:written add) wait-ms)
                                         r (waits/await! (:result add) wait-ms)]
                                     (swap! trace into [written r]) (status! written :written) (status! r :queued) r)) clients texts)
                  ids (mapv :submission-id receipts)
                  _ (check! (= 2 (count (set ids))) :distinct-submissions)
                  _ (swap! report assoc :submission-ids ids :selected-submission-id (ids 1) :stage :list-before)
                  page (waits/await! (:result (queue/list! conn ref {:limit 10})) wait-ms)]
              (swap! trace conj page) (status! page :listed)
              (check! (and (nil? (:next-cursor page))
                           (= (mapv vector ids clients texts)
                              (mapv #(vector (get % "id") (get % "clientUserMessageId") (get-in % ["input" 0 "text"])) (:submissions page)))
                           (every? #(and (= 1 (count (get % "input"))) (= "text" (get-in % ["input" 0 "type"]))) (:submissions page))) :pending-inputs)
              (swap! report assoc :listed-two? true :stage :selected-start)
              (drain-before!) (connection/release-messages! conn owner) (reset! claimed? false)
              (let [op (turn/start-queued! conn ref {:submission-id (ids 1)})
                    _ (reset! active-op op) buffered (atom []) selected-id (atom nil) auto (atom {})
                    save! (fn [frame source]
                            (check! (< (count @trace) 2048) :observation-limit)
                            (swap! trace conj frame)
                            (if @selected-id
                              (observe! auto ref #{(:turn-id active) @selected-id} frame source)
                              (swap! buffered conj [frame source])))
                    drain-turn! #(dotimes [_ 64] (when-let [frame (turn/next-message! op 0)] (save! frame :managed-side)))
                    wait-root! (fn [value ms]
                                 (let [deadline (+ (System/nanoTime) (* ms 1000000))]
                                   (loop []
                                     (drain-turn!)
                                     (let [r (deref value 10 ::waiting)]
                                       (cond (not= ::waiting r) (do (drain-turn!) r)
                                             (>= (System/nanoTime) deadline) (throw (ex-info "Selection root wait expired" {:kind :harness-timeout}))
                                             :else (recur))))))
                    started (wait-root! (:started op) wait-ms)]
                (swap! trace conj started) (status! started :started)
                (reset! selected-id (:turn-id started))
                (check! (and (seq @selected-id) (not= @selected-id (:turn-id active))) :selected-identity)
                (doseq [[frame source] @buffered] (observe! auto ref #{(:turn-id active) @selected-id} frame source))
                (reset! buffered [])
                (swap! report assoc :selected-turn-id @selected-id :stage :selected-terminal)
                (let [r (wait-root! (:result op) timeout)]
                  (swap! trace conj r)
                  (check! (and (= :completed (:status r)) (= "completed" (get-in r [:native :terminal "status"]))
                               (= (:id ref) (get-in r [:thread :id])) (= @selected-id (:turn-id r))
                               (= (markers 1) (str/trim (or (:text r) "")))) :selected-answer)
                  (swap! report assoc :selected-marker-ok? true :selected-terminal-status (:status r)))
                ;; Drain final managed side frames before adopting the connection lease.
                (drain-turn!) (connection/claim-messages! conn owner) (reset! claimed? true)
                (swap! report assoc :stage :automatic-tail)
                (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
                  (loop []
                    (when-not (:terminal @auto)
                      (when (>= (System/nanoTime) deadline)
                        (throw (ex-info "Remaining automatic turn wait expired" {:kind :harness-timeout})))
                      (if-let [frame (connection/next-message! conn 20 owner)]
                        (save! frame :connection)
                        (check! (not (:closed? (connection/snapshot conn))) :connection-closed))
                      (recur))))
                (swap! report assoc :automatic-turn-id (:turn-id @auto) :automatic-start-source (:start-source @auto)
                       :automatic-terminal-status (get-in @auto [:terminal "status"]))
                (check! (and (= "completed" (get-in @auto [:terminal "status"]))
                             (= (markers 0) (str/trim (or (:text @auto) "")))) :automatic-answer)
                (swap! report assoc :automatic-marker-ok? true :stage :list-after)
                (let [page (waits/await! (:result (queue/list! conn ref {:limit 10})) wait-ms)]
                  (swap! trace conj page) (status! page :listed)
                  (check! (and (empty? (:submissions page)) (nil? (:next-cursor page))) :queue-after)
                  (dotimes [_ 64] (when-let [frame (connection/next-message! conn 0 owner)] (save! frame :connection))))
                (swap! report assoc :observed-empty? true :stage :completed :status :completed))))))
      (catch Throwable t
        (when-let [op @active-op]
          (swap! trace conj {:turn-snapshot (turn/snapshot op) :settled-result (when (realized? (:result op)) @(:result op))}))
        (swap! trace conj {:exception (.getName (class t)) :data (ex-data t)})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (when @claimed? (connection/release-messages! conn owner))
        (connection/close! conn)
        (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (let [r (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed))
          r (if (and (= :closed (:closed-phase r)) (false? (:child-alive? r))) r (assoc r :status :failed))
          file (io/file "work/live-runs" (str "codex-queue-selection-" (java.util.UUID/randomUUID) ".edn"))]
      (.mkdirs (.getParentFile file)) (spit file (pr-str {:report r :trace @trace :closed @closed}))
      (assoc r :diagnostic-file (.getCanonicalPath file)))))
(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-codex-queue-selection-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir)]
    (try
      (assoc (exercise! (managed/codex-options cwd) (plan/thread-options cwd)
                        (str "CLAJENT_QUEUE_SELECTION_" (java.util.UUID/randomUUID)) 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
