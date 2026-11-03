(ns clajent.internal.codex-approval
  "Explicit responses to bounded, turn-owned approval requests; no automatic policy."
  (:require [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.process :as process]
            [clajent.internal.codex-id :as id]
            [clajent.internal.codex-rpc :as rpc]))

(defn- issue [kind reason] {:kind kind :transport :codex-app-server :reason reason})
(defn- reject! [reason] (throw (ex-info "Invalid approval response" (issue :invalid-input reason))))
(defn tracker [] (atom {:entries {} :seen #{} :closed? false :admitted-count 0}))
(defn expire! [tracker] (swap! tracker assoc :entries {} :closed? true))
(defn snapshot [tracker]
  (let [s @tracker phases (map :phase (vals (:entries s)))]
    {:observed-count (count (:seen s)) :pending-count (count (filter #{:pending} phases))
     :encoding-count (count (filter #{:encoding} phases)) :admitted-count (:admitted-count s)
     :closed? (:closed? s)}))

(defn pending
  "Still-pending entries as [id entry] pairs, in observation order. Read-only."
  [tracker]
  (->> (:entries @tracker) (filter #(= :pending (:phase (val %)))) (sort-by #(:seq (val %))) vec))

(defn- active? [conn turn]
  (and (not (:closed? @(:state conn))) (= :running (:phase @(:state turn)))
       (string? (:turn-id @(:state turn)))
       (not (realized? (:result turn)))
       (identical? (:owner turn) (:owner @(:consumer conn)))
       (not (:closed? @(:approvals turn)))))

(defn observe!
  "Own only matching thread/turn command approval server requests. Unknown methods
  and foreign scope remain caller messages. RPC ID is distinct from item/approval ID."
  [conn turn frame]
  (locking (:lock conn)
    (let [p (:params frame) rid (:id frame) tracker (:approvals turn)]
      (when (and (= :request (:type frame))
                 (= "item/commandExecution/requestApproval" (:method frame))
                 (active? conn turn)
                 (id/same? (get-in turn [:thread :id]) (get p "threadId"))
                 (= (:turn-id @(:state turn)) (get p "turnId")))
        (when-not (and (string? (get p "itemId"))
                       (integer? (get p "startedAtMs"))
                       (<= Long/MIN_VALUE (get p "startedAtMs") Long/MAX_VALUE)
                       (or (not (contains? p "kind")) (#{"command" "writeStdin"} (get p "kind"))))
          (throw (ex-info "Invalid command approval params" (issue :protocol :invalid-command-approval))))
        (if-let [entry (get-in @tracker [:entries rid])]
          (when-not (= (:params entry) p)
            (throw (ex-info "Approval ID reused with different request" (issue :protocol :approval-id-reused))))
          (do
            (when (>= (count (:seen @tracker)) 64)
              (throw (ex-info "Approval request limit exceeded" (issue :capacity :approval-overflow))))
            (swap! tracker #(-> % (update :seen conj rid)
                                (assoc-in [:entries rid] {:phase :pending :seq (count (:seen %)) :params p})))))))))

(defn params
  "The four simple installed command-approval decisions. Policy-amendment objects
  and other server methods are separate contracts; no untyped result escape hatch."
  [decision]
  (when-not (#{"accept" "acceptForSession" "decline" "cancel"} decision) (reject! :decision))
  {"decision" decision})

(defn- pending! [conn turn id]
  (when-not (active? conn turn) (reject! :turn-not-active))
  (let [entry (get-in @(:approvals turn) [:entries id])]
    (when-not (= :pending (:phase entry)) (reject! :approval-not-pending))
    entry))

(defn respond!
  "Respond once to an exact observed request ID. :result is local write evidence,
  not approval acceptance/tool execution. Terminal/close expiry prevents stale use."
  [conn turn id decision]
  (when-not (and (map? turn) (identical? conn (:connection turn))
                 (= :codex-app-server (:transport conn))) (reject! :wrong-connection))
  (when-not (rpc/request-id? id) (reject! :request-id))
  (let [entry (locking (:lock conn) (pending! conn turn id))
        response (params decision)
        token (Object.) tracker (:approvals turn)
        _ (locking (:lock conn)
            (pending! conn turn id)
            (swap! tracker assoc-in [:entries id] (assoc entry :phase :encoding :token token)))
        native {"id" id "result" response}]
    (try
      (let [written (stdio/send!
                     conn native
                     (fn []
                       (when-not (active? conn turn) (reject! :turn-not-active))
                       (let [current (get-in @tracker [:entries id])]
                         (when-not (and (= :encoding (:phase current)) (identical? token (:token current)))
                           (reject! :approval-not-pending))))
                     #(swap! tracker (fn [s] (-> s (assoc-in [:entries id :phase] :admitted)
                                                (update :admitted-count inc)))))
            result (promise)
            target {:request-id id :thread (:thread turn) :turn-id (:turn-id @(:state turn))
                    :native native}]
        (process/daemon! (str "clajent-codex-approval-" id)
                         (fn [] (deliver result (merge target @written))))
        (assoc target :written written :result result))
      (catch Throwable t
        ;; Encoding/admission failure sent nothing. Never resurrect an expired ID.
        (locking (:lock conn)
          (when (and (active? conn turn)
                     (identical? token (get-in @tracker [:entries id :token])))
            (swap! tracker assoc-in [:entries id] entry)))
        (throw t)))))
