(ns clajent.internal.claude-control
  "Connection-level interrupt correlation and conservative next-turn handover."
  (:require [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.process :as process])
  (:import (java.util UUID)))

(defn- issue [kind reason] {:kind kind :transport :claude-duplex :reason reason})
(defn router [] (atom {:pending {} :closed? false :error nil :uncertain? false :unmatched-count 0}))
(defn snapshot [router]
  (locking router
    (select-keys (assoc @router :pending-count (count (:pending @router)))
                 [:pending-count :closed? :uncertain? :unmatched-count])))

(defn handover! [router]
  (locking router
    (when (:closed? @router) (throw (ex-info "Claude controls closed" (:error @router))))
    (when (or (:uncertain? @router) (seq (:pending @router)))
      (throw (ex-info "Interrupt outcome must settle before handover"
                      (issue :busy (if (:uncertain? @router) :interrupt-uncertain :interrupt-pending)))))))

(defn pending-replies
  "Reply promises of interrupts still awaiting a response. Read-only; each is
  delivered on reply, abandonment or close."
  [router]
  (locking router (mapv :reply (vals (:pending @router)))))

(defn close! [router error]
  (locking router
    (when-not (:closed? @router)
      (let [pending (:pending @router)]
        (swap! router assoc :pending {} :closed? true :error error)
        (doseq [[_ {:keys [reply]}] pending] (deliver reply {:status :closed :error error})))
      true)))

(defn receive!
  "Route only matching control responses. Orphans/requests stay caller messages.
  An unknown matching subtype fails that request and leaves handover uncertain."
  [router frame]
  (locking router
    (when (:closed? @router) (throw (ex-info "Claude controls closed" (:error @router))))
    (if (and (= :control-response (:type frame))
             (nil? (get-in frame [:native "parent_tool_use_id"])))
      (if-let [entry (get-in @router [:pending (:id frame)])]
        (let [status (case (:subtype frame) "success" :ok "error" :control-error :protocol-error)]
          (swap! router (fn [s] (cond-> (update s :pending dissoc (:id frame))
                                 (= status :protocol-error) (assoc :uncertain? true))))
          (deliver (:reply entry) (assoc frame :status status))
          (assoc frame :type :matched-control))
        (do (swap! router update :unmatched-count inc) frame))
      frame)))

(defn- validate! [conn turn]
  (when-not (and (= :running (:phase @(:state turn)))
                 (string? (:session-id @(:state turn)))
                 (= (:session-id @(:state turn)) (:id @(:session-state conn)))
                 (not (realized? (:result turn)))
                 (identical? (:owner turn) (:owner @(:consumer conn))))
    (throw (ex-info "Interrupt requires the active observed Claude turn"
                    (issue :invalid-input :turn-not-active)))))

(defn- abandon! [router id error]
  (locking router
    (when-let [entry (get-in @router [:pending id])]
      (swap! router update :pending dissoc id)
      (deliver (:reply entry) {:status :abandoned :error error}))))

(defn- project [entry reply]
  (let [base {:request-id (:id entry) :turn-index (:turn-index entry)
              :session (:session entry) :native (:native reply)}]
    (case (:status reply)
      :ok (assoc base :status :acknowledged)
      :control-error (assoc base :status :failed
                            :error (assoc (issue :provider :interrupt-rejected)
                                          :native-error (get-in reply [:response "error"])))
      :protocol-error (assoc base :status :failed :error (issue :protocol :invalid-control-response))
      (assoc base :status :closed :error (:error reply)))))

(defn interrupt!
  "Correlated native interrupt; acknowledgment is not terminal interruption or tool
  termination. Unsettled/unknown responses block handover, never invoke host kill."
  [conn turn]
  (when-not (and (map? turn) (= :claude-duplex (:transport conn))
                 (identical? conn (:connection turn)))
    (throw (ex-info "Interrupt requires the turn's owned connection"
                    (issue :invalid-input :wrong-connection))))
  (let [router (:controls conn)
        entry (locking (:lock conn)
                (validate! conn turn)
                (handover! router)
                (let [entry {:id (str (UUID/randomUUID)) :reply (promise)
                             :turn-index (:turn-index @(:state turn))
                             :session {:provider :claude :id (:session-id @(:state turn))
                                       :connection-id (:connection-id @(:state conn))}}]
                  (locking router (swap! router assoc-in [:pending (:id entry)] entry))
                  entry))]
    (try
      (let [written (stdio/send! conn {"type" "control_request" "request_id" (:id entry)
                                      "request" {"subtype" "interrupt"}}
                                 #(validate! conn turn))
            result (promise)]
        (process/daemon! (str "clajent-claude-interrupt-" (:id entry))
                         (fn [] (deliver result (project entry @(:reply entry)))))
        (assoc entry :written written :result result))
      (catch Throwable t
        ;; send! only throws before queue admission: no remote control was sent.
        (abandon! router (:id entry) (or (ex-data t) (issue :protocol :interrupt-admission)))
        (throw t)))))
