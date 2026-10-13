(ns clajent.internal.codex-id
  "Codex UUID selectors and observed identity comparisons."
  (:require [clojure.string :as str]))

(defn uuid-string? [id]
  (and (string? id)
       (boolean (re-matches #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" id))))

(defn same? [a b]
  (and (string? a) (string? b) (= (str/lower-case a) (str/lower-case b))))
