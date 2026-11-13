(ns clajent.internal.codex-approval
  "Explicit responses to bounded, turn-owned server requests with explicit unsupported-request rejection."
  (:require [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.process :as process]
            [clajent.internal.codex-id :as id]
            [clajent.internal.codex-rpc :as rpc]
            [clajent.internal.data :as data]))

(defn- issue [kind reason] {:kind kind :transport :codex-app-server :reason reason})
(defn- reject! [reason] (throw (ex-info "Invalid approval response" (issue :invalid-input reason))))
(def request-cap 64)
(def unsupported-cap 64)
(def declined-memory 256)
(def foreign-cap 64)

(defn tracker
  "Typed approvals count in :seen (cap 64); manually handled unsupported requests in
  :unsupported-seen (separate cap). Declined requests are not tracked once answered;
  :foreign holds a bounded list of other-thread requests left for settlement."
  []
  (atom {:entries {} :seen #{} :unsupported-seen #{} :foreign [] :next-seq 0
         :closed? false :admitted-count 0}))
(defn declined-ledger
  "Connection-level memory of requests already given a default decline; bounded."
  []
  (atom {:ids #{} :order clojure.lang.PersistentQueue/EMPTY}))
(defn expire! [tracker] (swap! tracker assoc :entries {} :closed? true))
(defn snapshot [tracker]
  (let [s @tracker phases (map :phase (vals (:entries s)))]
    {:observed-count (+ (count (:seen s)) (count (:unsupported-seen s))) :pending-count (count (filter #{:pending} phases))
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
(defn- unsupported? [frame] (and (= :request (:type frame)) (not (typed-method? (:method frame)))))

(defn- claim!
  "Single compare-and-set of a request's phase from :pending. True only for the winner;
  the loser sees false and must do nothing."
  ([tracker rid to] (claim! tracker rid to nil))
  ([tracker rid to extra]
   (loop []
     (let [s @tracker entry (get-in s [:entries rid])]
       (when (= :pending (:phase entry))
         (or (compare-and-set! tracker s (assoc-in s [:entries rid] (merge entry {:phase to} extra)))
             (recur)))))))

(defn- claim-declined!
  "Atomically remember rid in the ledger; true only the first time (oldest forgotten past the bound)."
  [ledger rid]
  (loop []
    (let [s @ledger]
      (when-not (contains? (:ids s) rid)
        (let [order (conj (:order s) rid)
              evict? (> (count order) declined-memory)
              next-s {:ids (cond-> (conj (:ids s) rid) evict? (disj (peek order)))
                      :order (if evict? (pop order) order)}]
          (or (compare-and-set! ledger s next-s) (recur)))))))

(defn decline!
  "Default decline that depends on no turn: one JSON-RPC -32601 error, enqueued without
  blocking, at most once per request ID on the connection. Never throws; a failed enqueue
  is reported on the returned frame as :response-error."
  [conn frame]
  (if-not (claim-declined! (:declined conn) (:id frame))
    frame
    (let [native {"id" (:id frame)
                  "error" {"code" -32601
                           "message" (str "Unsupported Codex server request: " (:method frame))}}]
      (try (stdio/send! conn native nil)
           (assoc frame :response native)
           (catch Throwable t
             (assoc frame :response native
                    :response-error (select-keys (or (ex-data t) (issue :transport :decline-write))
                                                 [:kind :transport :reason])))))))

(defn connection-handle!
  "Connection-level handler: with no turn consuming messages (none claimed, or the
  turn already settled) an unsupported request is declined at once."
  [conn frame]
  (if (and (unsupported? frame)
           (locking (:lock conn)
             (let [tracker @(:approval-owner conn)]
               (or (nil? (:owner @(:consumer conn)))
                   (and tracker (:closed? @tracker))))))
    (decline! conn frame)
    frame))

(defn- in-scope? [turn p]
  (let [t (when (map? p) (get p "threadId"))]
    (or (nil? t) (id/same? (get-in turn [:thread :id]) t))))

(defn observe!
  "Track scoped approvals and all unsupported requests. Return true only for a new
  request. RPC ID is distinct from item/approval ID; duplicates never reopen."
  [conn turn frame]
  (locking (:lock conn)
    (let [p (:params frame) rid (:id frame) tracker (:approvals turn)]
      (when (and (= :request (:type frame))
                 (active? conn turn)
                 (if (typed-method? (:method frame))
                   (and (id/same? (get-in turn [:thread :id]) (get p "threadId"))
                        (= (:turn-id @(:state turn)) (get p "turnId")))
                   (in-scope? turn p)))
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
            (let [typed? (typed-method? (:method frame))
                  manual? (= :manual (:server-request-policy turn))]
              (when (and typed? (>= (count (:seen @tracker)) request-cap))
                (throw (ex-info "Approval request limit exceeded" (issue :capacity :approval-overflow))))
              (when (and (not typed?) manual? (>= (count (:unsupported-seen @tracker)) unsupported-cap))
                (throw (ex-info "Unsupported request limit exceeded" (issue :capacity :approval-overflow))))
              (swap! tracker (fn [s]
                               (-> s
                                   (cond-> typed? (update :seen conj rid)
                                           (and (not typed?) manual?) (update :unsupported-seen conj rid))
                                   (update :next-seq inc)
                                   (assoc-in [:entries rid] {:phase :pending :seq (:next-seq s)
                                                            :method (:method frame) :params p}))))
              true)))))))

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
        _ (when-not (locking (:lock conn)
                      (pending! conn turn id)
                      (claim! tracker id :encoding {:token token}))
            (reject! :approval-not-pending))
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
  "Observe a request. An unsupported request of this turn's thread is declined unless
  the turn opted into manual raw replies; the claim is a single compare-and-set, so an
  explicit reply and the default decline cannot both win. A request for another thread
  is kept for settlement. A failed decline is reported on the frame, never thrown."
  [conn turn frame]
  (let [tracker (:approvals turn)]
    (if (and (unsupported? frame) (not (in-scope? turn (:params frame))))
      (do (when (active? conn turn)
            (swap! tracker update :foreign #(if (< (count %) foreign-cap) (conj % frame) %)))
          frame)
      (let [new? (observe! conn turn frame)]
        (if (and new? (unsupported? frame) (not= :manual (:server-request-policy turn))
                 (claim! tracker (:id frame) :declining))
          (try (decline! conn frame)
               (finally (swap! tracker update :entries dissoc (:id frame))))
          frame)))))

(defn late!
  "A frame handled after the turn can no longer take replies (leftovers at settlement,
  a closed connection): decline an unsupported request at the connection level."
  [conn frame]
  (if (unsupported? frame) (decline! conn frame) frame))

(defn sweep!
  "At settlement, answer what nobody can answer any more: other-thread requests kept
  aside and unsupported requests still pending. Each reply is reported via report!."
  [conn turn report!]
  (let [tracker (:approvals turn)
        [old _] (swap-vals! tracker assoc :foreign [])
        pending (->> (:entries old)
                     (filter #(and (= :pending (:phase (val %))) (not (typed-method? (:method (val %))))))
                     (sort-by #(:seq (val %))))]
    (doseq [frame (:foreign old)] (report! (decline! conn frame)))
    (doseq [[rid entry] pending]
      (when (claim! tracker rid :declining)
        (report! (decline! conn {:type :request :id rid :method (:method entry)
                                 :params (:params entry)}))))))
