(ns clajent.internal.structured-request
  "Pure schema-stage intent, not an executable request or negotiated capability."
  (:require [clajent.internal.data :as data]
            [clajent.internal.turn-request :as turn]))

(def ^:private fields
  [[:provider #(contains? #{:claude :codex} %) [:enum :claude :codex]]
   [:output-schema data/json-schema? [:fn data/json-schema?]]])
(def schema
  [:and [:fn turn/plain-map?]
   (into [:map {:closed true}]
         (map (fn [[key _ field-schema]] [key field-schema]) fields))])

(defn- problem [intent]
  (cond
    (not (turn/plain-map? intent)) {:path [] :reason :not-a-map}
    (not (every? (set (map first fields)) (keys intent))) {:path [] :reason :unsupported-option}
    :else (some (fn [[key valid?]]
                  (cond
                    (not (contains? intent key)) {:path [key] :reason :missing-value}
                    (not (valid? (get intent key))) {:path [key] :reason :invalid-value})) fields)))
(defn check
  "Nil-pass shape checker; bounded first path/reason, no original value or schema."
  [intent]
  (when-let [p (problem intent)] {:problems [p]}))
(defn validate!
  "Return the original closed intent; schema shape does not prove semantic validity."
  [intent]
  (when-let [p (problem intent)]
    (throw (ex-info "Invalid structured schema intent" (assoc p :kind :invalid-input))))
  intent)
(defn plan
  "Schema-only intent for an explicitly selected provider; no owned session facts.
  Codex fragment must later pass actual owned turn admission via native authorities.
  Claude fragment belongs to opening, not per-turn mutation. Neither plan proves
  structured result extraction or effective native schema adoption.
  No encoding, opening, sending, extraction, JSON Schema validation or model activity."
  [intent]
  (validate! intent)
  (let [provider (:provider intent)
        base {:request intent :provider provider
              :transport (case provider :claude :claude-duplex :codex :codex-app-server)}]
    (case provider
      :codex (assoc base :status :planned :stage :turn-start
                    :provider-options {:output-schema (:output-schema intent)})
      :claude (assoc base :status :planned :stage :opening
                     :provider-options {:json-schema (:output-schema intent)}))))
