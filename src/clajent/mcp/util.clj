(ns clajent.mcp.util
  "What the clajent.mcp parts share: JSON key shapes and operation errors."
  (:require [clojure.string :as str]
            [presa.server :as server]))

(defn kebab-keys-one-level
  "The map's keys as kebab-case keywords, with values left as given."
  [m]
  (into {} (map (fn [[k v]] [(keyword (str/replace (name k) "_" "-")) v])) m))

(defn kebab-keys
  "Keys, recursively, as kebab-case keywords."
  [v]
  (cond (map? v) (into {} (map (fn [[k x]] [(keyword (str/replace (name k) "_" "-")) (kebab-keys x)])) v)
        (sequential? v) (mapv kebab-keys v)
        :else v))

(defn json-out
  "Keyword keys as snake_case strings and keyword values as strings. String
  keys (provider JSON such as structured :data) are left alone."
  [v]
  (cond (map? v) (into {} (map (fn [[k x]] [(if (keyword? k) (str/replace (name k) "-" "_") k) (json-out x)])) v)
        (sequential? v) (mapv json-out v)
        (keyword? v) (name v)
        :else v))

(defn guarded
  "Run f and return its value as a structured result; an ex-info (invalid
  input, an unknown reference, a busy session) becomes an isError result
  the model can read."
  [f]
  (try (server/structured (json-out (f)))
       (catch clojure.lang.ExceptionInfo e
         (server/tool-error (str (ex-message e)
                                 (when-let [d (not-empty (dissoc (ex-data e) :clajent.mcp/invalid))]
                                   (str " " (pr-str d))))))))
