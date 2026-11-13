(ns clajent.internal.session-data
  "Plain bounded shared fact shapes; not native state/identity proof or handle schemas."
  (:require [clajent.internal.codex-id :as id]
            [clajent.internal.data :as values]
            [clojure.string :as str]))

(defn counter? [x] (and (integer? x) (<= 0 x Long/MAX_VALUE)))
(defn plain-map? [x] (and (map? x) (not (record? x))))
(defn signed32? [x] (and (integer? x) (<= Integer/MIN_VALUE x Integer/MAX_VALUE)))
(defn pid? [x] (and (integer? x) (<= 1 x Long/MAX_VALUE)))
(def identity-limit 1024)
(defn identity-text? [x]
  (and (string? x) (<= (count x) identity-limit)
       (not (str/blank? x)) (not (str/includes? x "\u0000"))))
(def follow-up-limit-max 1024)
(defn follow-up-limit?
  "Opening :follow-up-limit domain: how many turns may wait behind a running one."
  [x] (and (integer? x) (<= 0 x follow-up-limit-max)))
(def error-kinds
  #{:invalid-input :busy :transport :protocol :rpc :timeout :executable :capacity :output-limit :cancelled :provider})
(def error-reasons
  #{:initialize-error :initialize-reply :initialize-wait :initialize :stdin :stdout :stderr
    :serialization :frame-too-large :message-overflow :write-overflow :connection-not-ready
    :invalid-thread-id :local-close :eof :launch :thread-projection :cleanup
    :thread-start-rejected :thread-start-wait :connection-closed :setup :turn-start :turn-result :turn-failed :missing-final-answer :interrupt :turn-control :interrupt-rejected :invalid-control-response :control-projection :turn-message-overflow :turn-pre-ack-overflow :side-observation :observation-interrupted
    :message-consumer :pending-writes :interrupt-pending :interrupt-uncertain :write-too-large
    :queue-cancelled :session-closed :idle-request-overflow})

(defn- scalar [pred] {:schema [:fn pred] :problem #(when-not (pred %) {:path [] :reason :invalid-value})})
(defn- enum [& values] (scalar (set values)))
(defn- nullable [spec]
  {:schema [:maybe (:schema spec)]
   :problem #(when-not (nil? %) ((:problem spec) %))})
(defn- shape [fields]
  {:schema [:and [:fn plain-map?]
            (into [:map {:closed true}]
                  (map (fn [[key required? spec]] [key {:optional (not required?)} (:schema spec)]) fields))]
   :problem
   (fn [value]
     (cond
       (not (plain-map? value)) {:path [] :reason :not-a-map}
       (not (every? (set (map first fields)) (keys value))) {:path [] :reason :unsupported-field}
       :else (some (fn [[key required? spec]]
                     (if-not (contains? value key)
                       (when required? {:path [key] :reason :missing-value})
                       (when-let [p ((:problem spec) (get value key))]
                         (update p :path #(into [key] %))))) fields)))})
(defn- tagged [variants]
  {:schema (into [:or] (map :schema (vals variants)))
   :problem (fn [value]
              (if-not (plain-map? value) {:path [] :reason :not-a-map}
                (if-let [spec (get variants (:status value))]
                  ((:problem spec) value)
                  {:path [:status] :reason :invalid-value})))})
(defn literal-contract
  "Closed plain map descriptors with exact literal leaves; no runtime state checks."
  [descriptor]
  (if (plain-map? descriptor)
    (shape (mapv (fn [[k v]] [k true (literal-contract v)])
                 (sort-by (comp str key) descriptor)))
    (enum descriptor)))
(defn checker
  "Spec-compatible nil-pass checker; first bounded path/reason, no original values."
  [spec]
  (fn [value] (when-let [p ((:problem spec) value)] {:problems [p]})))
(defn validate!
  "Shape only, return original data; provider/state/correlation semantics stay native."
  [spec value]
  (when-let [p ((:problem spec) value)]
    (throw (ex-info "Invalid managed-session fact shape" (assoc p :kind :contract))))
  value)

(def error
  (shape [[:kind true (scalar error-kinds)] [:reason true (scalar error-reasons)]
          [:transport false (enum :claude-duplex :codex-app-server)]
          [:rpc-code false (scalar signed32?)]]))
(def connection
  (shape [[:connection-id true (scalar id/uuid-string?)]
          [:pid true (scalar pid?)]
          [:phase true (enum :open :initializing :ready :closing :closed)]
          [:closed? true (scalar boolean?)] [:alive? true (scalar boolean?)]
          [:exit-code true (nullable (scalar signed32?))]
          [:close-error true (nullable error)]]))
(def thread
  (shape [[:provider true (enum :codex)] [:id true (scalar id/uuid-string?)]
          [:connection-id true (scalar id/uuid-string?)] [:status true (enum :created)]]))
(def opening
  (shape [[:provider true (enum :claude :codex)] [:transport true (enum :claude-duplex :codex-app-server)]
          [:connection true connection] [:initialization false (enum :completed)] [:thread false thread]
          [:context false (scalar plain-map?)]]))
(def observed
  (tagged
   {:unknown (shape [[:status true (enum :unknown)]])
    :known (shape [[:status true (enum :known)] [:id true (scalar identity-text?)]
                   [:kind true (enum :session :thread)] [:connection-id true (scalar id/uuid-string?)]
                   [:source true (enum :managed-init :thread-start)]])
    :withheld (shape [[:status true (enum :withheld)]
                      [:reason true (enum :identity-too-large :identity-invalid)]
                      [:observed-length false (scalar #(and (integer? %) (<= 0 % Integer/MAX_VALUE)))]])}))
(def snapshot
  (shape [[:provider true (enum :claude :codex)] [:transport true (enum :claude-duplex :codex-app-server)]
          [:connection true connection]
          [:identity true (shape [[:requested-id true (nullable (scalar id/uuid-string?))]
                                  [:observed true observed]])]
          [:queue true (shape [[:limit true (scalar follow-up-limit?)]
                               [:queued true (scalar follow-up-limit?)]])]
          [:idle-frames true (scalar counter?)] [:idle-dropped true (scalar counter?)]
          [:idle-requests true (scalar counter?)]]))
(defn path-text? [x]
  (and (string? x) (<= (count x) 4096) (not (str/blank? x)) (not (str/includes? x "\u0000"))))
(def codex-home
  "What closing did with a hermetic session's generated Codex home: :kept and
  :pending name the directory that still exists."
  (tagged {:removed (shape [[:status true (enum :removed)]])
           :restored (shape [[:status true (enum :restored)]])
           :kept (shape [[:status true (enum :kept)] [:path true (scalar path-text?)]])
           :pending (shape [[:status true (enum :pending)] [:path true (scalar path-text?)]])}))
(def cleanup
  (let [settled (shape [[:status true (enum :closed :incomplete :timeout)] [:connection true connection]
                        [:codex-home false codex-home]])
        absent (shape [[:status true (enum :not-started :unavailable)]])]
    (tagged {:closed settled :incomplete settled :timeout settled
             :failed (shape [[:status true (enum :failed)] [:error true error]])
             :not-started absent :unavailable absent})))
(def connection-schema (:schema connection))
(def opening-schema (:schema opening))
(def snapshot-schema (:schema snapshot))
(def cleanup-schema (:schema cleanup))

(def native-turn-id
  (tagged {:unknown (shape [[:status true (enum :unknown)]])
           :known (shape [[:status true (enum :known)] [:id true (scalar identity-text?)]
                          [:source true (enum :start-ack)]])
           :withheld (shape [[:status true (enum :withheld)]
                             [:reason true (enum :identity-too-large :identity-invalid)]
                             [:observed-length false (scalar #(and (integer? %) (<= 0 % Integer/MAX_VALUE)))]])}))
(def turn-result
  (let [common [[:provider true (enum :claude :codex)]
                [:transport true (enum :claude-duplex :codex-app-server)]]
        identity (shape [[:observed true observed] [:native-turn-id true native-turn-id]
                         [:local-turn-index true (nullable (scalar #(and (integer? %) (<= 0 % Long/MAX_VALUE))))]])
        terminal (fn [status answer error-spec]
                   (shape (into common [[:status true status] [:identity true identity]
                                        [:answer true answer] [:partial-text true (scalar string?)]
                                        [:error true error-spec]])))
        completed (terminal (enum :completed) (scalar string?) (scalar nil?))
        other (terminal (enum :failed :interrupted :closed :not-started) (scalar nil?) (nullable error))]
    (tagged {:completed completed :failed other :interrupted other :closed other :not-started other
             :pending (shape (into common [[:status true (enum :pending)] [:wait-status true (enum :expired)]]))})))
(def turn-result-schema (:schema turn-result))

(def control-request-id
  (tagged {:unknown (shape [[:status true (enum :unknown)]])
           :known (shape [[:status true (enum :known)]
                          [:id true (scalar #(or (identity-text? %) (and (integer? %) (<= Long/MIN_VALUE % Long/MAX_VALUE))))]
                          [:source true (enum :native-control)]])
           :withheld (shape [[:status true (enum :withheld)]
                             [:reason true (enum :identity-too-large :identity-invalid)]
                             [:observed-length false (scalar #(and (integer? %) (<= 0 % Integer/MAX_VALUE)))]])}))
(def control-receipt
  (let [common [[:provider true (enum :claude :codex)] [:transport true (enum :claude-duplex :codex-app-server)]
                [:action true (enum :interrupt)]]
        identity (shape [[:observed true observed] [:native-turn-id true native-turn-id]
                         [:local-turn-index true (nullable (scalar #(and (integer? %) (<= 0 % Long/MAX_VALUE))))]])
        terminal (fn [status error-spec]
                   (shape (into common [[:status true status] [:request-id true control-request-id]
                                        [:identity true identity] [:error true error-spec]])))
        ack (terminal (enum :acknowledged) (scalar nil?))
        other (terminal (enum :failed :closed) (nullable error))]
    (tagged {:acknowledged ack :failed other :closed other
             :pending (shape (into common [[:status true (enum :pending)] [:wait-status true (enum :expired)]]))})))
(def control-receipt-schema (:schema control-receipt))

(defn poll-timeout? [x] (and (integer? x) (<= 0 x Integer/MAX_VALUE)))
(defn native-frame? [x] (and (plain-map? x) (values/edn-data? x)))
(def side-observation
  (let [common [[:provider true (enum :claude :codex)]
                [:transport true (enum :claude-duplex :codex-app-server)]
                [:connection-id true (scalar id/uuid-string?)]
                [:source true (enum :managed-side :managed-root)]]]
    (tagged {:observed (shape (into common [[:status true (enum :observed)]
                                           [:native true (shape [[:frame true (scalar native-frame?)]])]]))
             :empty (shape (into common [[:status true (enum :empty)]]))})))
(def side-observation-schema (:schema side-observation))

(def turn-snapshot
  (shape [[:provider true (enum :claude :codex)] [:transport true (enum :claude-duplex :codex-app-server)]
          [:source true (enum :local-native-state :local-queue)] [:connection true connection]
          [:phase true (enum :queued :not-started
                             :starting :running :settling :closing :completed :failed :interrupted :closed)]
          [:queue-position false (scalar #(and (integer? %) (<= 0 % follow-up-limit-max)))]
          [:result-realized? true (scalar boolean?)]
          [:text-preview true (scalar #(and (string? %) (<= (count %) 240)))]
          [:event-count true (scalar counter?)]
          [:last-event-ms false (scalar counter?)]
          [:identity true (shape [[:observed true observed] [:native-turn-id true native-turn-id]
                                 [:local-turn-index true (nullable (scalar counter?))]])]
          [:callbacks true (shape [[:kind true (enum :claude-permission :codex-command-approval)]
                                  [:observed-count true (scalar counter?)] [:pending-count true (scalar counter?)]
                                  [:encoding-count true (scalar counter?)] [:admitted-count true (scalar counter?)]
                                  [:closed? true (scalar boolean?)]])]
          [:root-queue true (shape [[:limit true (scalar counter?)] [:dropped-count true (scalar counter?)]])]
          [:side-queue true (shape [[:limit true (scalar counter?)] [:dropped-count true (scalar counter?)]
                                    [:overflow true (enum :fail :drop)]])]
          [:error true (nullable error)]]))
(def turn-snapshot-schema (:schema turn-snapshot))

(def callback-request
  "One still-pending native callback. Common fields are copied from the native
  request, which stays whole under :native; nothing here is a grant or a policy."
  (let [id (scalar #(or (identity-text? %) (and (integer? %) (<= Long/MIN_VALUE % Long/MAX_VALUE))))
        native (scalar #(and (plain-map? %) (values/edn-data? %)))]
    {:claude-permission
     (shape [[:request-id true id] [:tool-name true (nullable (scalar string?))]
             [:input true (scalar values/edn-data?)] [:native true (shape [[:request true native]])]])
     :codex-command-approval
     (shape [[:request-id true id] [:method true (scalar string?)] [:item-id true (nullable (scalar string?))]
             [:command true (scalar values/edn-data?)] [:native true (shape [[:params true native]])]])}))
(def pending-callbacks
  (let [common [[:provider true (enum :claude :codex)] [:transport true (enum :claude-duplex :codex-app-server)]
                [:closed? true (scalar boolean?)]]
        request-list (fn [spec]
                       {:schema [:vector (:schema spec)]
                        :problem #(if-not (vector? %) {:path [] :reason :invalid-value}
                                    (some (fn [[n v]] (when-let [p ((:problem spec) v)] (update p :path (partial into [n]))))
                                          (map-indexed vector %)))})
        variant (fn [kind] (shape (into common [[:kind true (enum kind)]
                                                [:requests true (request-list (get callback-request kind))]])))
        variants {:claude-permission (variant :claude-permission)
                  :codex-command-approval (variant :codex-command-approval)}]
    {:schema (into [:or] (map :schema (vals variants)))
     :problem (fn [value]
                (if-not (plain-map? value) {:path [] :reason :not-a-map}
                  (if-let [spec (get variants (:kind value))]
                    ((:problem spec) value)
                    {:path [:kind] :reason :invalid-value})))}))
(def pending-callbacks-schema (:schema pending-callbacks))

(def callback-receipt
  "Local write evidence for one callback reply. Neither provider acknowledges a
  reply, so :written is the strongest status: not acceptance or tool execution."
  (let [common [[:provider true (enum :claude :codex)] [:transport true (enum :claude-duplex :codex-app-server)]
                [:action true (enum :callback-response)]]
        identity (shape [[:observed true observed] [:native-turn-id true native-turn-id]
                         [:local-turn-index true (nullable (scalar #(and (integer? %) (<= 0 % Long/MAX_VALUE))))]])
        terminal (fn [status error-spec]
                   (shape (into common [[:status true status] [:request-id true control-request-id]
                                        [:identity true identity] [:error true error-spec]])))]
    (tagged {:written (terminal (enum :written) (scalar nil?))
             :closed (terminal (enum :closed) (nullable error))
             :pending (shape (into common [[:status true (enum :pending)] [:wait-status true (enum :expired)]]))})))
(def callback-receipt-schema (:schema callback-receipt))
