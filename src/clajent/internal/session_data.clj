(ns clajent.internal.session-data
  "Plain bounded shared fact shapes; not native state/identity proof or handle schemas."
  (:require [clajent.internal.codex-id :as id]
            [clajent.internal.data :as values]
            [clojure.string :as str]))

(defn plain-map? [x] (and (map? x) (not (record? x))))
(defn signed32? [x] (and (integer? x) (<= Integer/MIN_VALUE x Integer/MAX_VALUE)))
(defn pid? [x] (and (integer? x) (<= 1 x Long/MAX_VALUE)))
(def identity-limit 1024)
(defn identity-text? [x]
  (and (string? x) (<= (count x) identity-limit)
       (not (str/blank? x)) (not (str/includes? x "\u0000"))))
(def error-kinds
  #{:invalid-input :transport :protocol :rpc :timeout :executable :capacity :output-limit :cancelled :provider})
(def error-reasons
  #{:initialize-error :initialize-reply :initialize-wait :initialize :stdin :stdout :stderr
    :serialization :invalid-utf8 :frame-too-large :message-overflow :write-overflow :connection-not-ready
    :invalid-thread-id :local-close :eof :launch :thread-projection :cleanup :missing-structured-output
    :thread-start-rejected :thread-start-wait :connection-closed :setup :turn-start :turn-result :turn-failed :missing-final-answer :interrupt :turn-control :interrupt-rejected :invalid-control-response :control-projection :turn-message-overflow :turn-pre-ack-overflow :side-observation :observation-interrupted})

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
          [:connection true connection] [:initialization false (enum :completed)] [:thread false thread]]))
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
                                  [:observed true observed]])]]))
(def cleanup
  (let [settled (shape [[:status true (enum :closed :incomplete :timeout)] [:connection true connection]])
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
(def turn-identity
  (shape [[:observed true observed] [:native-turn-id true native-turn-id]
          [:local-turn-index true (nullable (scalar #(and (integer? %) (<= 0 % Long/MAX_VALUE))))]]))
(def turn-result
  (let [common [[:provider true (enum :claude :codex)]
                [:transport true (enum :claude-duplex :codex-app-server)]]
        identity turn-identity
        terminal (fn [status answer error-spec]
                   (shape (into common [[:status true status] [:identity true identity]
                                        [:answer true answer] [:partial-text true (scalar string?)]
                                        [:error true error-spec]])))
        completed (terminal (enum :completed) (scalar string?) (scalar nil?))
        other (terminal (enum :failed :interrupted :closed) (scalar nil?) (nullable error))]
    (tagged {:completed completed :failed other :interrupted other :closed other
             :pending (shape (into common [[:status true (enum :pending)] [:wait-status true (enum :expired)]]))})))
(def turn-result-schema (:schema turn-result))

(def structured-output
  (tagged {:decoded (shape [[:status true (enum :decoded)] [:data true (scalar values/json-data?)]])
           :error (shape [[:status true (enum :error)]
                          [:reason true (enum :invalid-json-document :missing-structured-output :missing-final-answer)]])
           :not-evaluated (shape [[:status true (enum :not-evaluated)]
                                  [:reason true (enum :root-not-completed)]])}))
(def structured-root
  (let [terminal (fn [status error-spec]
                   (shape [[:status true status] [:identity true turn-identity]
                           [:partial-text true (scalar string?)] [:error true error-spec]]))
        completed (terminal (enum :completed) (scalar nil?))
        other (terminal (enum :failed :interrupted :closed) (nullable error))]
    (tagged {:completed completed :failed other :interrupted other :closed other})))
(def structured-turn-result
  (let [common [[:provider true (enum :claude :codex)] [:transport true (enum :claude-duplex :codex-app-server)]
                [:format true (enum :native-structured-output :json-document)]]
        base (shape (into common [[:status true (enum :settled)]
                                 [:root true structured-root] [:output true structured-output]]))
        paired? #(if (= :completed (get-in % [:root :status]))
                   (contains? #{:decoded :error} (get-in % [:output :status]))
                   (= :not-evaluated (get-in % [:output :status])))
        settled {:schema [:and (:schema base) [:fn paired?]]
                 :problem #(or ((:problem base) %)
                               (when-not (paired? %) {:path [:output :status] :reason :invalid-value}))}]
    (tagged {:settled settled
             :pending (shape (into common [[:status true (enum :pending)]
                                          [:wait-status true (enum :expired)]]))})))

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
                [:source true (enum :managed-side)]]]
    (tagged {:observed (shape (into common [[:status true (enum :observed)]
                                           [:native true (shape [[:frame true (scalar native-frame?)]])]]))
             :empty (shape (into common [[:status true (enum :empty)]]))})))
(def side-observation-schema (:schema side-observation))

(defn counter? [x] (and (integer? x) (<= 0 x Long/MAX_VALUE)))
(def turn-snapshot
  (shape [[:provider true (enum :claude :codex)] [:transport true (enum :claude-duplex :codex-app-server)]
          [:source true (enum :local-native-state)] [:connection true connection]
          [:phase true (enum :starting :running :settling :closing :completed :failed :interrupted :closed)]
          [:result-realized? true (scalar boolean?)]
          [:text-preview true (scalar #(and (string? %) (<= (count %) 240)))]
          [:event-count true (scalar counter?)]
          [:identity true (shape [[:observed true observed] [:native-turn-id true native-turn-id]
                                 [:local-turn-index true (nullable (scalar counter?))]])]
          [:callbacks true (shape [[:kind true (enum :claude-permission :codex-command-approval)]
                                  [:observed-count true (scalar counter?)] [:pending-count true (scalar counter?)]
                                  [:encoding-count true (scalar counter?)] [:admitted-count true (scalar counter?)]
                                  [:closed? true (scalar boolean?)]])]
          [:error true (nullable error)]]))
(def turn-snapshot-schema (:schema turn-snapshot))
