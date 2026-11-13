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
(def received-cap 1024)

(defn tracker
  "Turn-facing view: typed approvals count in :seen (cap 64); manually handled unsupported
  requests in :unsupported-seen (separate cap). Answer state lives in the connection ledger."
  []
  (atom {:entries {} :seen #{} :unsupported-seen #{} :next-seq 0
         :closed? false :admitted-count 0 :limit request-cap}))

(defn raise-limit!
  "Raise the typed-approval cap of tracker by n (requests handed over from idle)."
  [tracker n] (swap! tracker update :limit + n))

(defn ledger
  "Connection-level answer state of every server request, keyed by request id:
  :received, :claimed (by :typed, :manual, :default or :retry), :sent or :send-failed.
  Every id the connection has seen stays in the ledger; a :sent entry keeps only its
  sequence and method. A :received entry is tagged with the turn that owned the
  message lease when the connection received it (nil when idle)."
  []
  (atom {:entries {} :next-seq 0 :failed #{} :retrying? false}))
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

(defn- claim-tracker!
  "Single compare-and-set of a request's turn-view phase from :pending."
  [tracker rid to extra]
  (loop []
    (let [s @tracker entry (get-in s [:entries rid])]
      (when (= :pending (:phase entry))
        (or (compare-and-set! tracker s (assoc-in s [:entries rid] (merge entry {:phase to} extra)))
            (recur))))))

;; ---- ledger ---------------------------------------------------------------

(defn- transition!
  "Single compare-and-set of one ledger entry: when (ok? entry) holds, replace it with
  (f entry). True only for the winner; a loser (or a missing entry) does nothing."
  [conn rid ok? f]
  (let [ledger (:ledger conn)]
    (loop []
      (let [s @ledger entry (get-in s [:entries rid])]
        (when (and entry (ok? entry))
          (let [new (f entry)]
            (or (compare-and-set! ledger s (-> s (assoc-in [:entries rid] new)
                                               (update :failed (if (= :send-failed (:state new)) conj disj) rid)))
                (recur))))))))

(declare retry!)
(defn- state? [state] #(= state (:state %)))
(defn- closed? [conn] (:closed? @(:state conn)))

(defn- record!
  "Register a received request, tagged with the turn owning the message lease now.
  True the first time its id is seen, false for a replay of the same method, and
  :conflict when the id is held with a different method (the entry is left alone)."
  [conn frame]
  (let [ledger (:ledger conn) rid (:id frame)]
    (loop []
      (let [s @ledger]
        (if-let [entry (get-in s [:entries rid])]
          (if (= (:method entry) (:method frame)) false :conflict)
          (or (compare-and-set! ledger s
                                (-> s (update :next-seq inc)
                                    (assoc-in [:entries rid] {:state :received :seq (:next-seq s)
                                                              :turn (:owner @(:consumer conn))
                                                              :method (:method frame) :params (:params frame)})))
              (recur)))))))

(defn- claim! [conn rid by token]
  (transition! conn rid (state? :received) #(assoc % :state :claimed :by by :token token)))

(defn- release! [conn rid token]
  (transition! conn rid #(and (= :claimed (:state %)) (identical? token (:token %)))
               #(assoc % :state :received :by nil :token nil)))

(defn- mark-sent! [conn rid]
  (swap! (:ledger conn)
         (fn [s]
           (-> s (update :failed disj rid)
               (update-in [:entries rid] #(assoc (select-keys % [:seq :method]) :state :sent))))))

(defn- ensure-retry!
  "One light retry loop per connection while any answer is :send-failed."
  [conn]
  (let [ledger (:ledger conn)]
    (when-not (or (closed? conn) (:retrying? (first (swap-vals! ledger assoc :retrying? true))))
      (process/daemon!
       "clajent-codex-answer-retry"
       (fn []
         (loop []
           (Thread/sleep 25)
           (retry! conn)
           (when (:retrying? (swap! ledger (fn [s] (if (and (seq (:failed s)) (not (closed? conn)))
                                                     s (assoc s :retrying? false)))))
             (recur))))))))

(defn- mark-failed! [conn rid native]
  (transition! conn rid (state? :claimed) #(assoc % :state :send-failed :native native))
  (ensure-retry! conn))

(defn- send-claimed!
  "Enqueue a claimed answer; on enqueue the entry becomes :sent. Throws on failure."
  [conn rid native admit! commit!]
  (stdio/send! conn native admit!
               (fn [] (mark-sent! conn rid) (when commit! (commit!)))))

(defn retry!
  "Re-send every :send-failed answer once; never throws. Called by the next connection
  write, the light retry loop and the settlement sweep, until sent or the connection closes."
  [conn]
  (let [ledger (:ledger conn)]
    (when (and (seq (:failed @ledger)) (not (closed? conn)))
      (doseq [rid (:failed @ledger)]
        (let [native (get-in @ledger [:entries rid :native])]
          (when (and native (transition! conn rid (state? :send-failed) #(assoc % :state :claimed :by :retry)))
            (try (send-claimed! conn rid native nil nil)
                 (catch Throwable _ (mark-failed! conn rid native)))))))))

(defn- default-native [{:keys [id method]}]
  (if (typed-method? method)
    {"id" id "result" {"decision" "decline"}}
    {"id" id "error" {"code" -32601 "message" (str "Unsupported Codex server request: " method)}}))

(defn decline!
  "The default answer, which depends on no turn: claim the request in the ledger and
  enqueue one JSON-RPC -32601 decline.
  A loser of the claim is a no-op. Never throws; a failed enqueue is reported on the
  returned frame as :response-error and retried until sent or the connection closes."
  [conn frame]
  (let [rid (:id frame) native (default-native frame)]
    (if-not (claim! conn rid :default nil)
      frame
      (try (send-claimed! conn rid native nil nil)
           (assoc frame :response native)
           (catch Throwable t
             (mark-failed! conn rid native)
             (assoc frame :response native
                    :response-error (select-keys (or (ex-data t) (issue :transport :decline-write))
                                                 [:kind :transport :reason])))))))

(defn connection-handle!
  "Connection-level handler: record every request in the ledger. With no turn consuming
  messages (none claimed, or the turn already settled), or past the received cap, a new
  unsupported request is declined at once; otherwise a turn or its settlement sweep answers it."
  [conn frame]
  (if-not (= :request (:type frame))
    frame
    (let [[status now?] (locking (:lock conn)
                          (let [status (record! conn frame)]
                            [status
                             (and (true? status)
                                  (unsupported? frame)
                                  (or (> (count (filter (state? :received) (vals (:entries @(:ledger conn))))) received-cap)
                                      (let [tracker @(:approval-owner conn)]
                                        (or (nil? (:owner @(:consumer conn)))
                                            (and tracker (:closed? @tracker))))))]))]
      (retry! conn)
      (cond (= :conflict status) (assoc frame :protocol-violation (issue :protocol :request-id-reused))
            now? (decline! conn frame)
            :else frame))))

(defn- in-scope? [turn p]
  (let [t (when (map? p) (get p "threadId"))]
    (or (nil? t) (id/same? (get-in turn [:thread :id]) t))))

(defn observe!
  "Track scoped approvals and manually handled unsupported requests that the ledger still
  holds as :received. Return true only for a new request. RPC ID is distinct from
  item/approval ID; duplicates never reopen."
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
          (let [typed? (typed-method? (:method frame))
                manual? (= :manual (:server-request-policy turn))]
            (when (and typed? (>= (count (:seen @tracker)) (:limit @tracker request-cap)))
              (throw (ex-info "Approval request limit exceeded" (issue :capacity :approval-overflow))))
            (when (and (not typed?) manual? (>= (count (:unsupported-seen @tracker)) unsupported-cap))
              (throw (ex-info "Unsupported request limit exceeded" (issue :capacity :approval-overflow))))
            ;; Only a request the ledger still holds unanswered is exposed to this turn.
            (when (transition! conn rid (state? :received) identity)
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
  not approval acceptance/tool execution. Terminal/close expiry prevents stale use.
  The reply is claimed in the connection ledger first; a request the turn did not
  answer by settlement is declined by default, including one still being encoded."
  [conn turn id decision]
  (when-not (and (map? turn) (identical? conn (:connection turn))
                 (= :codex-app-server (:transport conn))) (reject! :wrong-connection))
  (when-not (rpc/request-id? id) (reject! :request-id))
  (let [entry (locking (:lock conn) (pending! conn turn id))
        response (response entry decision)
        token (Object.) tracker (:approvals turn)
        restore! #(locking (:lock conn)
                    (when (and (active? conn turn) (identical? token (get-in @tracker [:entries id :token])))
                      (swap! tracker assoc-in [:entries id] entry)))
        _ (when-not (locking (:lock conn)
                      (pending! conn turn id)
                      (claim-tracker! tracker id :encoding {:token token}))
            (reject! :approval-not-pending))
        _ (when-not (claim! conn id (if (typed-method? (:method entry)) :typed :manual) token)
            (restore!)
            (reject! :approval-not-pending))
        native (assoc response "id" id)]
    (try
      (let [written (send-claimed!
                     conn id native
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
        ;; Nothing was sent. Never resurrect an expired ID in the turn; give the claim back,
        ;; and when the turn can no longer take the reply, answer the request by default.
        (restore!)
        (release! conn id token)
        (when-not (or (active? conn turn) (typed-method? (:method entry)))
          (decline! conn {:type :request :id id :method (:method entry) :params (:params entry)}))
        (throw t)))))

(defn handle!
  "Observe a request. An unsupported request of this turn's thread is declined unless
  the turn opted into manual raw replies; the ledger claim is a single compare-and-set,
  so an explicit reply and the default decline cannot both win. A request for another
  thread stays in the ledger for the settlement sweep. A failed decline is reported on
  the frame, never thrown."
  [conn turn frame]
  (cond
    (not= :request (:type frame)) frame
    (:protocol-violation frame) frame
    (and (unsupported? frame) (not (in-scope? turn (:params frame)))) frame
    (and (unsupported? frame) (not= :manual (:server-request-policy turn)))
    (if (active? conn turn) (decline! conn frame) frame)
    :else (do (observe! conn turn frame) frame)))

(defn late!
  "A frame handled after the turn can no longer take replies (leftovers at settlement,
  a closed connection): decline a request at the connection level."
  [conn frame]
  (if (and (unsupported? frame) (not (:protocol-violation frame))) (decline! conn frame) frame))

(defn sweep!
  "At settlement, decline every request the ledger still holds as :received that was
  received under this turn's lease or while idle (other-thread, late and unanswered
  manual requests with the default error; typed approvals with their typed decline),
  oldest first, and retry failed answers. Each reply is reported via report!. A request
  another path has claimed (a reply being encoded) is answered by that path."
  [conn turn report!]
  (let [owner (:owner turn)
        due (->> (:entries @(:ledger conn))
                 (filter #(and (= :received (:state (val %)))
                               (or (nil? (:turn (val %))) (identical? owner (:turn (val %))))))
                 (sort-by #(:seq (val %))))]
    (doseq [[rid entry] due]
      (let [frame (decline! conn {:type :request :id rid :method (:method entry) :params (:params entry)})]
        (when (contains? frame :response) (report! frame))))
    (retry! conn)))
