(ns clajent.internal.claude-permission
  "Explicit responses to bounded, turn-owned permission requests; no automatic policy."
  (:require [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.process :as process]
            [clajent.internal.data :as data]
            [clojure.string :as str]))

(defn- issue [kind reason] {:kind kind :transport :claude-duplex :reason reason})
(defn- reject! [reason] (throw (ex-info "Invalid permission response" (issue :invalid-input reason))))
(def request-limit 64)
(defn tracker [] (atom {:entries {} :seen #{} :closed? false :admitted-count 0 :limit request-limit}))
(defn raise-limit! [tracker n] (swap! tracker update :limit + n))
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
       (string? (:session-id @(:state turn)))
       (= (:session-id @(:state turn)) (:id @(:session-state conn)))
       (not (realized? (:result turn)))
       (identical? (:owner turn) (:owner @(:consumer conn)))
       (not (:closed? @(:permissions turn)))))

(defn observe!
  "Caller retains the raw frame separately. Only root, active, matching-context
  can_use_tool requests are owned; pre-admission orphans/children remain unowned."
  [conn turn frame]
  (locking (:lock conn)
    (let [native (:native frame) id (:id frame) tracker (:permissions turn)]
      (when (and (= :control-request (:type frame)) (= "can_use_tool" (:subtype frame))
                 (nil? (get native "parent_tool_use_id")) (active? conn turn)
                 (or (not (contains? native "session_id"))
                     (= (get native "session_id") (:id @(:session-state conn)))))
        (if-let [entry (get-in @tracker [:entries id])]
          (when-not (= (:request entry) (:request frame))
            (throw (ex-info "Permission ID reused with different request"
                            (issue :protocol :permission-id-reused))))
          (do
            (when (>= (count (:seen @tracker)) (:limit @tracker))
              (throw (ex-info "Permission request limit exceeded" (issue :capacity :permission-overflow))))
            (swap! tracker #(-> % (update :seen conj id)
                                (assoc-in [:entries id] {:phase :pending :seq (count (:seen %)) :request (:request frame)})))))))))

(defn params
  "Pure decision mapping. Plain allow keeps an observed JSON object input; absent/
  null input needs explicit replacement. Never default unknown input to an object."
  [request decision]
  (when-not (and (map? decision) (not (record? decision))) (reject! :decision))
  (case (:behavior decision)
    "allow"
    (let [input (if (contains? decision :updated-input) (:updated-input decision) (get request "input"))]
      (when-not (and (every? #{:behavior :updated-input} (keys decision))
                     (map? input) (data/json-data? input)) (reject! :allow-input))
      {"behavior" "allow" "updatedInput" input})
    "deny"
    (let [message (:message decision)]
      (when-not (and (= #{:behavior :message} (set (keys decision)))
                     (string? message) (not (str/includes? message "\u0000"))) (reject! :deny-message))
      {"behavior" "deny" "message" message})
    (reject! :behavior)))

(defn- pending! [conn turn id]
  (when-not (active? conn turn) (reject! :turn-not-active))
  (let [entry (get-in @(:permissions turn) [:entries id])]
    (when-not (= :pending (:phase entry)) (reject! :permission-not-pending))
    entry))

(defn respond!
  "Respond once to an exact observed request ID. :result is local write evidence,
  not permission acceptance/tool execution. Terminal/close expiry prevents stale use."
  [conn turn id decision]
  (when-not (and (map? turn) (identical? conn (:connection turn))
                 (= :claude-duplex (:transport conn))) (reject! :wrong-connection))
  (when-not (and (string? id) (not (str/blank? id))) (reject! :request-id))
  (let [entry (locking (:lock conn) (pending! conn turn id))
        response (params (:request entry) decision)
        token (Object.) tracker (:permissions turn)
        _ (locking (:lock conn)
            (pending! conn turn id)
            (swap! tracker assoc-in [:entries id] (assoc entry :phase :encoding :token token)))
        native {"type" "control_response"
                "response" {"request_id" id "subtype" "success" "response" response}}]
    (try
      (let [written (stdio/send!
                     conn native
                     (fn []
                       (when-not (active? conn turn) (reject! :turn-not-active))
                       (let [current (get-in @tracker [:entries id])]
                         (when-not (and (= :encoding (:phase current)) (identical? token (:token current)))
                           (reject! :permission-not-pending))))
                     #(swap! tracker (fn [s] (-> s (assoc-in [:entries id :phase] :admitted)
                                                (update :admitted-count inc)))))
            result (promise)
            target {:request-id id :turn-index (:turn-index @(:state turn))
                    :session {:provider :claude :id (:session-id @(:state turn))
                              :connection-id (:connection-id @(:state conn))}
                    :native native}]
        (process/daemon! (str "clajent-claude-permission-" id)
                         (fn [] (deliver result (merge target @written))))
        (assoc target :written written :result result))
      (catch Throwable t
        ;; Encoding/admission failure sent nothing. Never resurrect an expired ID.
        (locking (:lock conn)
          (when (and (active? conn turn)
                     (identical? token (get-in @tracker [:entries id :token])))
            (swap! tracker assoc-in [:entries id] entry)))
        (throw t)))))
