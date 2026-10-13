(ns clajent.internal.codex-path
  "Lexical supported native path shapes, without filesystem inspection or normalization."
  (:require [clojure.string :as str])
  (:import (java.io File)))

(defn absolute-root? [x]
  (and (string? x) (not (str/includes? x "\u0000")) (.isAbsolute (File. ^String x))))

(defn absolute-roots?
  "A vector of literal host-absolute NUL-free strings; empty and duplicate roots
  are preserved. Field-specific nullability belongs to the request validator."
  [x]
  (and (vector? x) (every? absolute-root? x)))
