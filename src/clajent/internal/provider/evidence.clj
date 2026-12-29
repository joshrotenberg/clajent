(ns clajent.internal.provider.evidence
  "What a provider entry reads its stream with: the bounds, session and
  terminal bookkeeping, token accounting and error classes that do not belong
  to one CLI. clajent.internal.evidence drives an entry with these."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]))

(def partial-limit 8192)
(def retained-string-limit 4096)

(defn nonblank-string? [x]
  (and (string? x) (not (str/blank? x))))

(defn compact-text [s]
  (subs s (max 0 (- (count s) partial-limit))))

(defn protocol-problem [evidence message]
  (if (:protocol-error evidence)
    evidence
    (assoc evidence :protocol-error {:kind :protocol :message message})))

(defn observe-session [evidence id provided?]
  (cond
    (not provided?) evidence
    (not (nonblank-string? id)) (protocol-problem evidence "Invalid native session identifier")
    (and (:session-id evidence) (not= id (:session-id evidence)))
    (protocol-problem evidence "Native session identifier changed during one invocation")
    :else (assoc evidence :session-id id)))

(defn observe-terminal [evidence native]
  (if (:terminal evidence)
    (protocol-problem evidence "Multiple terminal events for one invocation")
    (assoc evidence :terminal native)))

(defn cut [^String s]
  ;; Do not end on the high half of a surrogate pair.
  (let [end (if (Character/isHighSurrogate (.charAt s (dec retained-string-limit)))
              (dec retained-string-limit)
              retained-string-limit)]
    (subs s 0 end)))

(defn bound-strings
  "[x' cut?]: x with every string longer than retained-string-limit cut to it."
  [native]
  (let [cut? (volatile! false)
        bounded (walk/postwalk (fn [x]
                                 (if (and (string? x) (> (count x) retained-string-limit))
                                   (do (vreset! cut? true) (cut x))
                                   x))
                               native)]
    [bounded @cut?]))

(defn valid-count? [x]
  (or (nil? x) (and (integer? x) (not (neg? x)))))

(defn usage
  "native-usage's counts under the common names of usage-keys (native key to
  common key), leaving out absent and invalid ones; nil when there are none."
  [usage-keys native-usage]
  (when (map? native-usage)
    (not-empty
     (reduce-kv (fn [result native-key common-key]
                  (let [value (get native-usage native-key)]
                    (if (and (contains? native-usage native-key) (valid-count? value))
                      (assoc result common-key value)
                      result)))
                {} usage-keys))))

(defn accounting-error
  "A :protocol error when terminal's usage is not an object or holds an invalid
  count for one of usage-keys, or, for a provider that reports cost (cost?),
  when its cost is invalid; else nil. usage-key is the terminal key that holds
  the counts, \"usage\" by default."
  ([usage-keys cost? terminal] (accounting-error usage-keys cost? terminal "usage"))
  ([usage-keys cost? terminal usage-key]
   (let [native-usage (get terminal usage-key)
         cost (or (get terminal "total_cost_usd") (get terminal "cost_usd"))]
     (cond
       (and (some? native-usage) (not (map? native-usage)))
       {:kind :protocol :message "Native terminal usage is not an object"}
       (and (map? native-usage)
            (some #(and (contains? native-usage %) (not (valid-count? (get native-usage %))))
                  (keys usage-keys)))
       {:kind :protocol :message "Native terminal token counts are invalid"}
       (and cost? (some? cost) (not (and (number? cost) (not (neg? cost)))))
       {:kind :protocol :message "Native terminal cost is invalid"}))))

(defn provider-error-message [terminal fallback]
  (or (when (nonblank-string? (get terminal "result")) (get terminal "result"))
      (when (nonblank-string? (get terminal "message")) (get terminal "message"))
      (when (nonblank-string? (get-in terminal ["error" "message"]))
        (get-in terminal ["error" "message"]))
      (when (and (sequential? (get terminal "errors"))
                 (every? string? (get terminal "errors"))
                 (seq (get terminal "errors")))
        (str/join "; " (get terminal "errors")))
      fallback))

(def capacity-statuses
  "HTTP statuses that mean the provider is rate limited or overloaded."
  #{429 503 529})

(defn epoch-instant
  "Unix seconds as an ISO-8601 instant string, or nil when x is not a positive
  integer before the year 10000."
  [x]
  (when (and (integer? x) (< 0 x 253402300800))
    (str (java.time.Instant/ofEpochSecond (long x)))))

(defn usage-limit
  "A :usage-limit error class, with :resets-at when resets-at is Unix seconds
  (see epoch-instant) and :limit-type when limit-type is a nonblank string."
  [resets-at limit-type]
  (let [resets-at (epoch-instant resets-at)]
    (cond-> {:kind :usage-limit}
      resets-at (assoc :resets-at resets-at)
      (nonblank-string? limit-type) (assoc :limit-type limit-type))))

(defn most-specific
  "Of the error maps in classes (nils skipped), from the turn's own failure to
  the rollout's turn error: the first :usage-limit, which outranks every other
  kind, else the first more specific than :provider, else the first."
  [classes]
  (let [classes (remove nil? classes)]
    (or (some #(when (= :usage-limit (:kind %)) %) classes)
        (some #(when-not (= :provider (:kind %)) %) classes)
        (first classes))))
