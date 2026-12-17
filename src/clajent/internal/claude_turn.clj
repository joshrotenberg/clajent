(ns clajent.internal.claude-turn
  "One managed root-scoped text turn; native Claude results have no expected-turn ID."
  (:require [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.process :as process]
            [clajent.internal.evidence :as evidence]
            [clajent.internal.claude-control :as control]
            [clajent.internal.claude-permission :as permission]
            [clojure.string :as str])
  (:import (java.util.concurrent ArrayBlockingQueue TimeUnit)))

(defn- issue [kind reason] {:kind kind :transport :claude-duplex :reason reason})
(defn- fail! [reason] (throw (ex-info "Invalid Claude turn evidence" (issue :protocol reason))))
(defn- nonblank? [x] (and (string? x) (not (str/blank? x)) (not (str/includes? x "\u0000"))))
(defn- tail [s n] (subs s (max 0 (- (count s) n))))
(defn snapshot [turn]
  (locking (get-in turn [:connection :lock])
    (let [s @(:state turn)]
      (assoc (dissoc s :last-event-ns :finished-ns)
             :last-event-ms (quot (- (or (:finished-ns s) (System/nanoTime)) (:last-event-ns s)) 1000000)
             :permissions (permission/snapshot (:permissions turn))))))
(defn next-message! [turn timeout-ms]
  (.poll ^ArrayBlockingQueue (:messages turn) timeout-ms TimeUnit/MILLISECONDS))
(def root-limit 256)
(defn next-root-message! [turn timeout-ms]
  (.poll ^ArrayBlockingQueue (:root-messages turn) timeout-ms TimeUnit/MILLISECONDS))

(def side-limit 64)

(defn- side!
  "Queue a side frame. Under :side-overflow :drop a full queue counts the frame as
  dropped, except a server request: that still fails the turn."
  [turn frame]
  (when-not (.offer ^ArrayBlockingQueue (:messages turn) frame)
    (if (and (= :drop (:side-overflow turn)) (not (stdio/server-request? frame)))
      (swap! (:state turn) update :side-dropped-count inc)
      (throw (ex-info "Claude turn side queue overflow" (issue :capacity :turn-message-overflow))))))

(defn- root!
  "Copy a frame already consumed as root evidence. A full root queue only counts
  the frame as dropped; it never fails the turn or changes its evidence."
  [turn frame]
  (when-not (.offer ^ArrayBlockingQueue (:root-messages turn) frame)
    (swap! (:state turn) update :root-dropped-count inc)))

(defn- session-ref [conn]
  (when-let [id (:id @(:session-state conn))]
    {:provider :claude :id id :connection-id (:connection-id @(:state conn))}))

(defn- bind-init! [conn turn native]
  (let [id (get native "session_id")]
    (when-not (nonblank? id) (fail! :invalid-session-id))
    (locking (:lock conn)
      (when-let [known (:id @(:session-state conn))]
        (when-not (= known id) (fail! :session-changed)))
      (when-let [requested (:requested-session-id conn)]
        (when-not (.equalsIgnoreCase ^String requested ^String id)
          (throw (ex-info "Observed Claude session does not match requested ID"
                          (assoc (issue :protocol :session-mismatch)
                                 :expected-session-id requested :observed-session-id id)))))
      (swap! (:session-state conn) assoc :id id)
      (swap! (:state turn) assoc :session-id id))
    (deliver (:session turn) (session-ref conn))))

(defn remember-terminal! [conn native]
  (when (nonblank? (get native "uuid"))
    (swap! (:session-state conn) update :terminal-uuids
           #(vec (take-last 64 (conj % (get native "uuid")))))))

(defn- duplicate? [conn native]
  (and (nonblank? (get native "uuid"))
       (some #{(get native "uuid")} (:terminal-uuids @(:session-state conn)))))

(defn- root? [native] (nil? (get native "parent_tool_use_id")))
(defn- init? [native] (and (= "system" (get native "type")) (= "init" (get native "subtype"))))

(defn- observe [conn turn collected frame]
  (let [native (:native frame) type (get native "type") known (:id @(:session-state conn))]
    (cond
      (or (not= :event (:type frame)) (not (root? native)))
      (do (permission/observe! conn turn frame)
          (side! turn frame) (update collected :side-count inc))
      (init? native)
      (do (bind-init! conn turn native) (side! turn frame) (update collected :side-count inc))
      (and (contains? native "session_id") (not (nonblank? (get native "session_id"))))
      (fail! :invalid-session-id)
      (or (and known (contains? native "session_id") (not= known (get native "session_id")))
          (and (= type "result") (duplicate? conn native)))
      (do (side! turn frame) (update collected :side-count inc))
      (= type "result")
      (do
        (when-not known (fail! :missing-observed-session))
        (when-not (= known (get native "session_id")) (fail! :missing-terminal-session))
        (locking (:lock conn)
          (swap! (:state turn) assoc :phase :settling :last-event-ns (System/nanoTime))
          (permission/expire! (:permissions turn))
          (remember-terminal! conn native))
        (root! turn frame)
        (assoc (update collected :event-count inc) :terminal native))
      (and (not known) (#{"assistant" "stream_event"} type))
      (do (side! turn frame) (update collected :side-count inc))
      (#{"assistant" "stream_event"} type)
      (let [updated (evidence/observe :claude collected native)]
        (when (:protocol-error updated) (fail! :invalid-root-evidence))
        (swap! (:state turn) assoc :event-count (:event-count updated) :last-event-ns (System/nanoTime)
               :text-preview (tail (or (:partial-text updated) "") 240))
        (root! turn frame)
        updated)
      :else (do (side! turn frame) (update collected :side-count inc)))))

(defn- project [conn turn collected]
  (let [terminal (:terminal collected) subtype (get terminal "subtype")
        text (get terminal "result") error? (get terminal "is_error")
        _ (when-not (and (nonblank? subtype) (boolean? error?)) (fail! :invalid-terminal))
        error (cond
                (or error? (not= subtype "success"))
                (assoc (issue :provider :turn-failed) :native-subtype subtype
                       :native-errors (get terminal "errors"))
                (not (string? text)) (issue :protocol :missing-final-answer))]
    {:status (if error :failed :completed) :turn-index (:turn-index @(:state turn))
     :session (session-ref conn) :text (if (string? text) text "")
     :usage nil :cost-usd nil :error error
     :native {:terminal terminal :partial-text (:partial-text collected)
              :event-count (:event-count collected) :side-count (:side-count collected)}}))

(defn- run-turn [conn turn preexisting requests owner]
  ;; Frames queued at write admission are context/orphans, never this turn's result.
  (doseq [frame preexisting]
    (let [native (:native frame)]
      (when (and (= :event (:type frame)) (root? native))
        (when (init? native) (bind-init! conn turn native))
        (when (= "result" (get native "type")) (remember-terminal! conn native)))))
  (when-let [session (session-ref conn)]
    (swap! (:state turn) assoc :session-id (:id session))
    (deliver (:session turn) session))
  (let [write @(:written turn)]
    ;; Even a close racing the local flush can leave authoritative queued evidence.
    (swap! (:state turn) assoc :phase (if (= :closed (:status write)) :closing :running))
    ;; Server requests that arrived while idle go first, through the normal path, so
    ;; they can be answered like any other; the ordinary frames follow them.
    ;; Server requests among the preexisting frames take the same observation as live ones.
    (loop [collected (let [collected (reduce #(observe conn turn %1 %2)
                                             {:partial-text "" :event-count 0
                                              :side-count (count (remove stdio/server-request? preexisting))}
                                             requests)]
                       (reduce (fn [collected frame]
                                 (if (stdio/server-request? frame)
                                   (observe conn turn collected frame)
                                   (do (side! turn frame) collected)))
                               collected preexisting))]
      (if (:terminal collected)
        (project conn turn collected)
        (if-let [frame (or (stdio/next-message! conn 25 owner)
                           ;; The reader queues its last frames before it marks the
                           ;; connection closed: once closed, take what it left.
                           (when (:closed? (stdio/snapshot conn))
                             (stdio/next-message! conn 0 owner)))]
          (recur (observe conn turn collected frame))
          (if (:closed? (stdio/snapshot conn))
            {:status :closed :session (session-ref conn) :text (:partial-text collected)
             :error (:close-error @(:state conn))
             :native {:partial-text (:partial-text collected) :event-count (:event-count collected)}}
            (recur collected)))))))

(defn validate-write-state!
  "Pure existing raw-write handover guard; caller owns locking/lease admission."
  [state]
  (when (seq (:pending-writes state))
    (throw (ex-info "Raw writes are still pending" {:kind :busy :reason :pending-writes}))))

(defn start!
  "One literal root text turn. :written is local flush; :session is observed context,
  not a native turn-start ack. Result is separate. No retry, queue or steer fallback."
  [conn prompt]
  (when-not (and (= :claude-duplex (:transport conn)) (:session-state conn) (nonblank? prompt))
    (throw (ex-info "Claude connection and nonblank literal prompt required" {:kind :invalid-input})))
  (let [owner (Object.) preexisting (atom []) requests (atom []) held-count (atom 0)]
    (stdio/claim-messages! conn owner)
    (try
      (let [index (locking (:lock conn)
                    (control/handover! (:controls conn))
                    (let [index (:next-turn @(:session-state conn))]
                      (swap! (:session-state conn) update :next-turn inc') index))
            turn {:connection conn :owner owner :permissions (permission/tracker)
                  :side-overflow @(:side-overflow conn)
                  :session (promise) :result (promise)
                  :root-messages (ArrayBlockingQueue. root-limit)
                  :state (atom {:last-event-ns (System/nanoTime) :phase :starting :turn-index index :session-id nil
                                :event-count 0 :text-preview "" :root-dropped-count 0 :side-dropped-count 0})}
            admit! (fn []
                     (control/handover! (:controls conn))
                     (when-not (identical? owner (:owner @(:consumer conn)))
                       (throw (ex-info "Turn no longer owns the connection" (issue :invalid-input :turn-not-active))))
                     (validate-write-state! @(:state conn))
                     (reset! (:permission-owner conn) (:permissions turn))
                     (reset! requests (stdio/take-requests! conn))
                     (loop [frames (let [held (stdio/take-held! conn)]
                                     (reset! held-count (count held))
                                     held)]
                       (if-let [frame (stdio/next-message! conn 0 owner)]
                         (recur (conj frames frame)) (reset! preexisting frames))))
            written (stdio/send! conn {"type" "user" "message" {"role" "user" "content" prompt}
                                       "parent_tool_use_id" nil} admit!)
            ;; Every request and held frame handed over from idle fits, beside the usual
            ;; side budget, and each request may be a pending permission.
            turn (assoc turn :written written
                        :messages (ArrayBlockingQueue. (+ side-limit (count @requests) @held-count)))
            _ (permission/raise-limit! (:permissions turn) (count @requests))]
        (process/daemon!
         (str "clajent-claude-turn-" index)
         (fn []
           (let [result (assoc (try (run-turn conn turn @preexisting @requests owner)
                             (catch Throwable t
                               (let [cause (or (ex-data t) (issue :protocol :turn-projection))]
                                 (stdio/close! conn cause)
                                 {:status :failed :session (session-ref conn) :error cause
                                  :text (:text-preview @(:state turn))}))) :turn-index index)]
             (deliver (:session turn) {:status (:status result) :error (:error result)})
             (locking (:lock conn)
               (permission/expire! (:permissions turn))
               (when (identical? (:permissions turn) @(:permission-owner conn))
                 (reset! (:permission-owner conn) nil))
               (swap! (:state turn) assoc :finished-ns (System/nanoTime)
                      :phase (:status result) :error (:error result)
                      :event-count (or (get-in result [:native :event-count]) (:event-count @(:state turn))))
               (stdio/release-messages! conn owner))
             (deliver (:result turn) result))))
        turn)
      (catch Throwable t
        (stdio/return-requests! conn @requests)
        (stdio/release-messages! conn owner)
        (throw t)))))

(def interrupt! control/interrupt!)
(def respond-permission! permission/respond!)
