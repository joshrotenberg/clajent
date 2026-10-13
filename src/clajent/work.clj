(ns clajent.work
  "Optional work definitions and local checks. Functions are ordinary host code,
  never a sandbox or an interpreted contract language."
  (:require [clajent.internal.request :as request]
            [clajent.internal.data :as data]
            [clajent.internal.session-data :as session-data]
            [clajent.internal.turn-request :as turn-request]
            [clojure.string :as str]))

(defn- fail! [message data]
  (throw (ex-info message data)))

(defn- callable? [value]
  ;; Maps, vectors, sets and keywords implement IFn but are not checker functions.
  (and (ifn? value)
       (not (or (coll? value) (keyword? value) (symbol? value)))))

(defn- plain-data?
  "Accept EDN problem data, including the finite seqs returned by spec/explain-data.
  A traversal budget prevents a malformed infinite return from blocking forever."
  [value]
  (let [remaining (volatile! 10000)]
    (letfn [(plain? [x]
              (and (pos? (vswap! remaining dec))
                   (cond
                     (or (nil? x) (string? x) (char? x) (boolean? x)
                         (number? x) (keyword? x) (symbol? x)
                         (uuid? x) (inst? x)) true
                     (record? x) false
                     (map? x) (every? (fn [[k v]] (and (plain? k) (plain? v))) x)
                     (or (vector? x) (set? x) (seq? x)) (every? plain? x)
                     :else false)))]
      (plain? value))))

(defn- error-data [^Throwable error]
  {:class (.getName (class error))
   :message (or (.getMessage error) (.getName (class error)))})

(defn- validate-spec! [spec]
  (when-not (map? spec)
    (fail! "Work definition must be a map" {:kind :invalid-work :stage :definition}))
  (when-let [unknown (seq (remove #{:id :input-check :prompt :output :accept} (keys spec)))]
    (fail! "Unknown work definition keys"
           {:kind :invalid-work :stage :definition :keys (vec unknown)}))
  (when-not (callable? (:prompt spec))
    (fail! "Work :prompt must be a function" {:kind :invalid-work :stage :definition :key :prompt}))
  (doseq [k [:input-check :accept]
          :when (contains? spec k)]
    (when-not (callable? (get spec k))
      (fail! "Work check must be a function" {:kind :invalid-work :stage :definition :key k})))
  (when (and (contains? spec :id) (not (plain-data? (:id spec))))
    (fail! "Work :id must be plain EDN data" {:kind :invalid-work :stage :definition :key :id}))
  (when (contains? spec :output)
    (let [output (:output spec)]
      (when-not (map? output)
        (fail! "Work :output must be a map" {:kind :invalid-work :stage :definition :key :output}))
      (when-let [unknown (seq (remove #{:json-schema :check} (keys output)))]
        (fail! "Unknown work output keys"
               {:kind :invalid-work :stage :definition :keys (vec unknown)}))
      (when (and (contains? output :check) (not (callable? (:check output))))
        (fail! "Work output :check must be a function"
               {:kind :invalid-work :stage :definition :key :output/check}))))
  spec)

(defn- perform-check [kind checker value]
  (try
    (let [problems (checker value)]
      (cond
        (nil? problems) {:kind kind :status :passed :problems nil}
        (plain-data? problems) {:kind kind :status :rejected :problems problems}
        :else {:kind kind :status :error
               :error {:kind :invalid-checker-return
                       :message "Checker must return nil or finite plain EDN problem data (under 10,000 values)"}}))
    (catch Throwable error
      {:kind kind :status :error
       :error (assoc (error-data error) :kind :checker-exception)})))

(defn- check-input! [spec input]
  (when-let [checker (:input-check spec)]
    (let [result (perform-check :input checker input)]
      (case (:status result)
        :passed nil
        :rejected (fail! "Work input was rejected"
                         {:kind :input-rejected :stage :input :problems (:problems result)})
        :error (fail! "Work input checker failed"
                      {:kind :preparation-error :stage :input :error (:error result)})))))

(defn- render-prompt! [spec input]
  (let [prompt (try
                 ((:prompt spec) input)
                 (catch Throwable error
                   (throw (ex-info "Work prompt rendering failed"
                                   {:kind :preparation-error :stage :prompt
                                    :error (assoc (error-data error) :kind :prompt-exception)}
                                   error))))]
    (when-not (and (string? prompt) (not (str/blank? prompt)))
      (fail! "Work prompt must render a nonblank string"
             {:kind :preparation-error :stage :prompt
              :error {:kind :invalid-prompt :message "Expected a nonblank string"}}))
    prompt))

(defn prepare
  "Check input and render an ordinary common request without managed I/O.

  execution-options is a common request's settings (:provider, :cwd, etc.),
  excluding :prompt and :output-schema. Pass :binary/:on-event separately to
  core/plan, core/start! or core/run!. Input/rendering functions should be pure;
  their purity is the caller's responsibility. Work id is stored as :work-id in
  request metadata. Throws ex-info on invalid definitions or preparation errors."
  [spec input execution-options]
  (validate-spec! spec)
  (when-not (map? execution-options)
    (fail! "Work execution options must be a map"
           {:kind :invalid-request :stage :preparation}))
  (doseq [k [:prompt :output-schema]
          :when (contains? execution-options k)]
    (fail! "Work owns prompt and output schema; omit them from execution options"
           {:kind :invalid-request :stage :preparation :key k}))
  (check-input! spec input)
  (let [prompt (render-prompt! spec input)]
    (let [metadata (:metadata execution-options)]
      (when (and (contains? execution-options :metadata) (not (map? metadata)))
        (fail! "Request metadata must be a map"
               {:kind :invalid-request :stage :preparation :key :metadata}))
      (when (and (contains? spec :id) (contains? metadata :work-id)
                 (not= (:id spec) (:work-id metadata)))
        (fail! "Work id conflicts with execution metadata :work-id"
               {:kind :invalid-request :stage :preparation :key :metadata/work-id}))
      (let [prepared (cond-> (assoc execution-options :prompt prompt)
                       (contains? (:output spec) :json-schema)
                       (assoc :output-schema (get-in spec [:output :json-schema]))
                       (contains? spec :id)
                       (assoc :metadata (assoc (or metadata {}) :work-id (:id spec))))]
        (request/validate-data prepared {})
        prepared))))

(defn prepare-session
  "Prepare a text work request for an owned managed session, without native I/O.
  Options is a closed plain map containing only optional :provider-options;
  its exact container is retained, while provider-specific validation/admission
  belongs to session/turn-plan and start-turn!. Input checks and rendering share
  legacy work semantics. Caller functions are ordinary host code, not sandboxed.
  Returns {:work-id local-id :request exact-common-turn-request}; work-id stays
  local provenance. Structured schema presence is explicitly unsupported."
  [spec input options]
  (validate-spec! spec)
  (turn-request/validate-options! options)
  (when (or (contains? (:output spec) :json-schema)
            (contains? (:provider-options options) :output-schema))
    (fail! "Structured managed work needs a separate preparation contract"
           {:kind :invalid-request :stage :preparation
            :reason :structured-session-output-unsupported}))
  (check-input! spec input)
  (let [prepared (assoc options :prompt (render-prompt! spec input))]
    (turn-request/validate-envelope! prepared)
    {:work-id (:id spec) :request prepared}))

(defn- check-output-value [spec input execution-result value]
  (let [base {:work-id (:id spec) :checks []}
        output-check (get-in spec [:output :check])
        acceptance-check (:accept spec)
        output-result (when output-check (perform-check :output output-check value))
        checks (cond-> [] output-result (conj output-result))]
    (if (and output-result (not= :passed (:status output-result)))
      (cond-> (assoc base :status (:status output-result) :checks checks)
        (= :error (:status output-result))
        (assoc :stage :output :error (:error output-result)))
      (let [acceptance-result (when acceptance-check
                                (perform-check :acceptance acceptance-check
                                               {:input input :result execution-result :value value}))
            checks (cond-> checks acceptance-result (conj acceptance-result))]
        (cond-> (assoc base :status (if (and acceptance-result
                                             (not= :passed (:status acceptance-result)))
                                      (:status acceptance-result)
                                      :accepted)
                       :checks checks)
          (= :error (:status acceptance-result))
          (assoc :stage :acceptance :error (:error acceptance-result)))))))

(defn- check-value [spec input execution-result structured? value-key]
  (let [base {:work-id (:id spec) :checks []}
        output-check (get-in spec [:output :check])
        acceptance-check (:accept spec)]
    (cond
      (not= :completed (:status execution-result))
      (assoc base :status :not-evaluated :reason :execution-not-completed)

      (and structured? (not (contains? execution-result value-key)))
      (assoc base :status :rejected
             :checks [{:kind :output :status :rejected
                       :problems {:reason :missing-structured-output}}])

      (not (or output-check acceptance-check))
      (assoc base :status :not-evaluated :reason :no-checks)

      :else (check-output-value spec input execution-result (get execution-result value-key)))))

(defn check
  "Return a separate local contract report without changing the execution result.

  A checker passes only on nil. Other plain EDN values reject; exceptions or
  malformed returns are errors. Output checking precedes acceptance. Acceptance
  receives {:input input :result result :value output} and may intentionally do
  caller-controlled verification I/O. No generic JSON Schema validation occurs."
  [spec input execution-result]
  (validate-spec! spec)
  (when-not (map? execution-result)
    (fail! "Execution result must be a map" {:kind :invalid-request :stage :check}))
  (let [structured? (contains? (:output spec) :json-schema)]
    (check-value spec input execution-result structured? (if structured? :data :text))))

(defn check-session
  "Check a plain common await-turn result as text, without waiting or provider I/O.
  Shared shape validation precedes checker invocation. Noncompleted results are
  not evaluated; completed exact :answer is the value. Acceptance receives the
  original input/result, preserving identity and whitespace, with a separate report.
  Structured work is unsupported here; JSON-looking text is never parsed/coerced.
  Checkers are ordinary caller host functions, not a sandbox or automatically pure.
  Shape validity/local acceptance is not native completion or permission proof."
  [spec input session-result]
  (validate-spec! spec)
  (session-data/validate! session-data/turn-result session-result)
  (when (and (= :completed (:status session-result))
             (contains? (:output spec) :json-schema))
    (fail! "Structured managed work needs a separate output contract"
           {:kind :invalid-request :stage :check :reason :structured-session-output-unsupported}))
  (check-value spec input session-result false :answer))

(defn- bounded-check-errors [report]
  ;; New structured reports omit arbitrary caller exception messages/data. Legacy
  ;; work reports retain their existing diagnostic behavior.
  (let [sanitize (fn [error]
                   (if (= :checker-exception (:kind error))
                     (cond-> {:kind :checker-exception}
                       (:class error) (assoc :class (subs (:class error) 0 (min 240 (count (:class error))))))
                     error))]
    (cond-> (update report :checks
                    #(mapv (fn [check] (cond-> check (:error check) (update :error sanitize))) %))
      (:error report) (update :error sanitize))))

(defn check-structured-session
  "Check a plain await-structured-turn report, without waiting or parsing text.
  Shared report shape and any declared work JSON schema root validate before host
  callbacks. Schema may be absent or object/boolean intent; no schema validation,
  matching to requested native schema, adoption or grant is inferred.
  Only settled completed decoded output is checked, preserving exact nil/false data.
  Output then acceptance share nil-pass semantics; acceptance receives original
  input/report/value. Pending/noncompleted/decode-error/no-checks skip callbacks.
  Separate local report never rewrites the root or output. Caller functions are
  ordinary host code, not sandboxed/pure; exception messages/data are omitted."
  [spec input structured-result]
  (validate-spec! spec)
  (session-data/validate! session-data/structured-turn-result structured-result)
  (when (and (contains? (:output spec) :json-schema)
             (not (data/json-schema? (get-in spec [:output :json-schema]))))
    (fail! "Structured work schema intent must be object or boolean JSON data"
           {:kind :invalid-work :stage :check :key :output/json-schema :reason :invalid-value}))
  (let [base {:work-id (:id spec) :checks []}]
    (cond
      (or (not= :settled (:status structured-result))
          (not= :completed (get-in structured-result [:root :status])))
      (assoc base :status :not-evaluated :reason :execution-not-completed)

      (not= :decoded (get-in structured-result [:output :status]))
      (assoc base :status :not-evaluated :reason :structured-output-not-decoded)

      (not (or (get-in spec [:output :check]) (:accept spec)))
      (assoc base :status :not-evaluated :reason :no-checks)

      :else (bounded-check-errors
             (check-output-value spec input structured-result (get-in structured-result [:output :data]))))))
