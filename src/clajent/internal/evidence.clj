(ns clajent.internal.evidence
  "One parser and bounded evidence projection for native CLI JSON streams.
  What belongs to one CLI (its events, terminal event, errors and accounting)
  comes from its provider entry (see clajent.internal.provider)."
  (:require [clajent.internal.provider :as provider]
            [clajent.internal.provider.evidence :as ev]
            [clajent.internal.strict-json :as strict-json]))

(def retained-string-limit ev/retained-string-limit)

(def bound-strings ev/bound-strings)

(defn- entry [provider]
  (or (provider/get provider)
      (throw (ex-info "Unknown provider" {:kind :invalid-input :provider provider}))))

(defn parse-line
  "Decode one JSON event, retaining all provider-owned keys as strings.
  Malformed documents and event envelopes throw :kind :protocol."
  [provider line]
  (try
    (let [value (strict-json/read-document line)]
      (when-not (and (map? value) (ev/nonblank-string? (get value "type")))
        (throw (ex-info "Expected a JSON object with a nonblank type" {})))
      value)
    (catch Exception e
      (throw (ex-info "Cannot decode provider event"
                      {:kind :protocol :provider provider :line line
                       :cause (.getMessage e)} e)))))

(defn initial
  "Empty evidence for one invocation. :retain-events opts into a bounded event copy."
  [execution-options]
  (cond-> {}
    (contains? execution-options :retain-events)
    (assoc :retain-limit (:retain-events execution-options))))

(defn- retain [entry evidence native]
  (let [limit (:retain-limit evidence)]
    (cond
      (not (and limit (contains? (:retained-types entry) (get native "type")))) evidence
      (>= (count (:events evidence)) limit) (update evidence :events-dropped (fnil inc 0))
      :else (let [[bounded cut?] (bound-strings native)]
              (cond-> (update evidence :events (fnil conj []) bounded)
                cut? (update :events-truncated (fnil inc 0)))))))

(defn observe
  "Accumulate compact evidence. Event history is kept only when evidence came from
  `initial` with :retain-events: the first N qualifying events, strings bounded.
  Callback delivery is separate bounded observation and can lose events without
  changing authoritative evidence. :partial-text retains at most the last 8192
  characters of current root message progress. Claude parent-tagged child records
  cannot replace root evidence."
  [provider evidence native]
  (let [entry (entry provider)
        evidence (-> evidence
                     (update :event-count (fnil inc 0))
                     (assoc :last-event-type (get native "type")))]
    (retain entry ((:observe entry) evidence native) native)))

(defn event
  "Project a deliberately small normalized vocabulary, always preserving :native."
  [provider native]
  ((:event (entry provider))
   {:type :unknown :data {:native-type (get native "type")} :native native}
   native))

(def ^:private provider-kinds
  #{:provider :max-turns :max-budget :invalid-schema :capacity :usage-limit})

(defn- usage-key
  "The terminal event key that holds the provider's token counts."
  [entry]
  (:usage-key entry "usage"))

(defn- terminal-error [entry evidence context]
  (let [terminal (:terminal evidence)]
    (or (:protocol-error evidence)
        (when-not terminal {:kind :protocol :message "Missing native terminal event"})
        ((:terminal-error entry) evidence context)
        (ev/accounting-error (:usage-keys entry) (:cost? entry) terminal (usage-key entry)))))

(defn- summed-usage
  ;; Claude result usage covers only its own segment of a continued invocation,
  ;; while total_cost_usd is cumulative, so usage is summed and cost is not. A
  ;; count is summed only when every segment reports it; otherwise it is unknown
  ;; and left out, and a segment with no usage makes the whole usage unknown.
  [usage-keys usage-key results]
  (let [counts (map #(ev/usage usage-keys (get % usage-key)) results)]
    (when (and (seq counts) (every? some? counts))
      (not-empty
       (into {} (for [k (keys (first counts))
                      :when (every? #(contains? % k) counts)]
                  [k (reduce + (map k counts))]))))))

(defn retention
  "Retained events and their accounting for :native, or nil when not requested."
  [evidence]
  (when-let [limit (:retain-limit evidence)]
    (let [events (or (:events evidence) [])]
      {:events events
       :event-retention {:limit limit :retained (count events)
                         :dropped (or (:events-dropped evidence) 0)
                         :truncated (or (:events-truncated evidence) 0)
                         :string-limit retained-string-limit}})))

(defn project
  "Project collected native evidence into terminal common fields.
  Context includes :request, :exit-code, :stderr, and what the provider's
  entry reads: for Codex :last-message, :turn-error, the error the session
  rollout recorded for a failed turn, and :rollout-context, the rollout's last
  context size for the turn (see clajent.internal.provider.codex).
  The caller adds identity/duration and may override transport/cancellation status."
  [provider evidence {:keys [request exit-code stderr] :as context}]
  (let [entry (entry provider)
        evidence (if-let [f (:with-context entry)] (f evidence context) evidence)
        terminal (:terminal evidence)
        schema? (contains? request :output-schema)
        raw-usage (get terminal (usage-key entry))
        native-text ((:final-text entry) evidence context)
        session-error (when-let [f (:session-error entry)] (f evidence request))
        base-error (terminal-error entry evidence context)
        error (or (when (and (integer? exit-code) (not (zero? exit-code)))
                    (assoc (cond (provider-kinds (:kind base-error)) base-error
                                 ;; The process failed without a provider error for
                                 ;; the turn: the entry may know a more specific one.
                                 :else (or (when-let [f (:exit-error entry)] (f evidence base-error context))
                                           {:kind :provider :message "Provider exited unsuccessfully"}))
                           :provider-exit-code exit-code))
                  base-error
                  (when-not (integer? exit-code)
                    {:kind :transport :message "Provider exit status is unavailable"}))
        decoded (when-let [f (and schema? (some? native-text) (:decode entry))] (f native-text))
        error (or error (:error decoded) session-error)
        cost (when-let [f (:cost entry)] (f terminal))
        native (cond-> (merge {:terminal terminal :exit-code exit-code :stderr (or stderr "")
                               :partial-text (:partial-text evidence)
                               :event-count (or (:event-count evidence) 0)
                               :last-event-type (:last-event-type evidence)
                               :usage raw-usage}
                              (retention evidence))
                 (:turn-error evidence) (assoc :turn-error (:turn-error evidence))
                 (:intermediate-results evidence) (assoc :intermediate-results (:intermediate-results evidence))
                 session-error (assoc :session-error session-error)
                 (:native-error evidence) (assoc :error-event (:native-error evidence)
                                                 :error-events (:native-errors evidence))
                 (:protocol-error evidence) (assoc :protocol-error (:protocol-error evidence))
                 (:native entry) ((:native entry) evidence context))
        result {:status (if error :failed :completed)
                :text (or native-text (when error (:partial-text evidence)) "")
                :session (when (:session-id evidence) {:provider provider :id (:session-id evidence)})
                :usage (summed-usage (:usage-keys entry) (usage-key entry) (conj (vec (:intermediate-results evidence)) terminal))
                :context-size ((:context-size entry) evidence context)
                :cost-usd cost
                :schema-validation (if schema? :not-performed :not-requested)
                :error (cond-> error
                         (and error (integer? exit-code)) (assoc :provider-exit-code exit-code))
                :native native}]
    (merge result
           (when-let [f (:data entry)] (f terminal))
           (when (contains? decoded :data) {:data (:data decoded)}))))
