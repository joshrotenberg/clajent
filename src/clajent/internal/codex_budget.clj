(ns clajent.internal.codex-budget
  "Validated native rollout-budget config; no host accounting or cost ceiling."
  (:require [clojure.string :as str]))

(def ^:private fields
  #{:limit-tokens :reminder-at-remaining-tokens :sampling-token-weight :prefill-token-weight})

(defn- invalid! [path message]
  (throw (ex-info message {:kind :invalid-input
                           :path (into [:provider-options :rollout-budget] path)})))

(defn validate [budget]
  (when-not (and (map? budget) (not (record? budget)))
    (invalid! [] "Expected an ordinary rollout-budget map"))
  (when-let [unknown (seq (remove fields (keys budget)))]
    (throw (ex-info "Unknown rollout-budget fields"
                    {:kind :unsupported-configuration
                     :path [:provider-options :rollout-budget] :keys (vec unknown)})))
  (let [limit (:limit-tokens budget)]
    (when-not (and (integer? limit) (pos? limit) (<= limit Long/MAX_VALUE))
      (invalid! [:limit-tokens] "Expected a positive integer within signed 64-bit range"))
    (when (contains? budget :reminder-at-remaining-tokens)
      (let [reminders (:reminder-at-remaining-tokens budget)]
        (when-not (vector? reminders)
          (invalid! [:reminder-at-remaining-tokens] "Expected a vector of reminder thresholds"))
        (doseq [[i threshold] (map-indexed vector reminders)]
          (when-not (and (integer? threshold) (pos? threshold) (< threshold limit))
            (invalid! [:reminder-at-remaining-tokens i]
                      "Reminder thresholds must be positive integers below the limit")))))
    (doseq [key [:sampling-token-weight :prefill-token-weight]
            :when (contains? budget key)]
      (let [weight (get budget key)]
        (when-not (and (number? weight) (not (neg? weight))
                       (Double/isFinite (double weight)))
          (invalid! [key] "Expected a finite nonnegative weight representable as a native 64-bit float")))))
  budget)

(defn config-override [budget]
  (validate budget)
  (str "features.rollout_budget={enabled=true,limit_tokens=" (:limit-tokens budget)
       ",reminder_at_remaining_tokens=["
       (str/join "," (get budget :reminder-at-remaining-tokens []))
       "],sampling_token_weight=" (Double/toString (double (get budget :sampling-token-weight 1.0)))
       ",prefill_token_weight=" (Double/toString (double (get budget :prefill-token-weight 1.0))) "}"))
