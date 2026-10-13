(ns clajent.internal.data
  "Predicates for values crossing the public data boundary.")

(defn edn-data?
  "True for ordinary, printable EDN data; rejects functions and runtime objects."
  [x]
  (cond
    (or (nil? x) (string? x) (boolean? x) (char? x) (keyword? x)
        (symbol? x) (number? x) (uuid? x) (inst? x)) true
    (record? x) false
    (map? x) (every? (fn [[k v]] (and (edn-data? k) (edn-data? v))) x)
    (or (vector? x) (list? x) (set? x)) (every? edn-data? x)
    :else false))

(defn json-data?
  "JSON-compatible data with string object keys and vectors for arrays."
  [x]
  (cond
    (or (nil? x) (string? x) (boolean? x)) true
    (number? x) (and (not (ratio? x))
                     (or (not (or (float? x) (double? x)))
                         (Double/isFinite (double x))))
    (record? x) false
    (map? x) (every? (fn [[k v]] (and (string? k) (json-data? v))) x)
    (vector? x) (every? json-data? x)
    :else false))

(defn json-schema?
  "Supported schema root: a JSON-compatible object or boolean. This checks data
  shape only, not JSON Schema semantics, vocabulary or provider effectiveness."
  [x]
  (and (or (map? x) (boolean? x)) (json-data? x)))
