(ns clajent.internal.codex-approval
  "Explicit responses to bounded, turn-owned server requests with explicit unsupported-request rejection."
  (:require [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.process :as process]
            [clajent.internal.codex-id :as id]
            [clajent.internal.codex-rpc :as rpc]
            [clajent.internal.data :as data]))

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

(def command-method "item/commandExecution/requestApproval")
(def file-method "item/fileChange/requestApproval")
(defn typed-method? [method] (contains? #{command-method file-method} method))

(defn observe!
  "Track scoped approvals and all unsupported requests. Return true only for a new
  request. RPC ID is distinct from item/approval ID; duplicates never reopen."
  [conn turn frame]
  (locking (:lock conn)
    (let [p (:params frame) rid (:id frame) tracker (:approvals turn)]
      (when (and (= :request (:type frame))
                 (active? conn turn)
                 (or (not (typed-method? (:method frame)))
                     (and (id/same? (get-in turn [:thread :id]) (get p "threadId"))
                          (= (:turn-id @(:state turn)) (get p "turnId")))))
        (when (and (= command-method (:method frame))
                   (not (and (string? (get p "itemId"))
                       (integer? (get p "startedAtMs"))
                       (<= Long/MIN_VALUE (get p "startedAtMs") Long/MAX_VALUE)
                       (or (not (contains? p "kind")) (#{"command" "writeStdin"} (get p "kind"))))))
          (throw (ex-info "Invalid command approval params" (issue :protocol :invalid-command-approval))))
        (if-let [entry (get-in @tracker [:entries rid])]
          (do (when-not (and (= (:params entry) p) (= (:method entry) (:method frame)))
                (throw (ex-info "Approval ID reused with different request" (issue :protocol :approval-id-reused))))
              false)
          (do
            (when (>= (count (:seen @tracker)) 64)
              (throw (ex-info "Approval request limit exceeded" (issue :capacity :approval-overflow))))
            (swap! tracker #(-> % (update :seen conj rid)
                                (assoc-in [:entries rid] {:phase :pending :seq (count (:seen %))
                                                         :method (:method frame) :params p})))
            true))))))

(defn params
  "The four simple installed command-approval decisions. Policy-amendment objects
  and other server methods are separate contracts; no untyped result escape hatch."
  [decision]
  (when-not (#{"accept" "acceptForSession" "decline" "cancel"} decision) (reject! :decision))
  {"decision" decision})

(defn- response [entry decision]
  (case (:method entry)
    "item/commandExecution/requestApproval" {"result" (params decision)}
    "item/fileChange/requestApproval"
    (do (when-not (#{"accept" "decline"} decision) (reject! :decision))
        {"result" {"decision" decision}})
    (do
      (when-not (and (map? decision) (not (record? decision))
                     (or (= #{:result} (set (keys decision)))
                         (and (= #{:error} (set (keys decision)))
                              (map? (:error decision))
                              (integer? (get (:error decision) "code"))
                              (string? (get (:error decision) "message"))))
                     (data/json-data? (or (:error decision) (:result decision))))
        (reject! :decision))
      (if (contains? decision :result) {"result" (:result decision)} {"error" (:error decision)}))))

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
        response (response entry decision)
        token (Object.) tracker (:approvals turn)
        _ (locking (:lock conn)
            (pending! conn turn id)
            (swap! tracker assoc-in [:entries id] (assoc entry :phase :encoding :token token)))
        native (assoc response "id" id)]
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

(defn handle!
  "Observe a request; reject unsupported methods unless the turn opted into manual
  raw replies. Keep the response beside the request in the caller observation."
  [conn turn frame]
  (let [new? (observe! conn turn frame)]
    (if (and new? (not (typed-method? (:method frame)))
             (not= :manual (:server-request-policy turn)))
      (let [reply (respond! conn turn (:id frame)
                            {:error {"code" -32601
                                     "message" (str "Unsupported Codex server request: " (:method frame))}})]
        (assoc frame :response (:native reply)))
      frame)))
