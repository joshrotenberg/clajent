(ns dogfood.accept-final-review
  "Caller-selected acceptance, preserving the provider's original manifest."
  (:require [clojure.edn :as edn] [clojure.java.io :as io]
            [clojure.string :as str] [clojure.data.json :as json])
  (:import [java.security MessageDigest]))
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn save! [file value]
  (spit file (binding [*print-length* nil *print-level* nil] (str (pr-str value) "\n"))))
(defn -main [directory]
  (let [file (io/file directory "attempt.edn") original (edn/read-string (slurp file))
        provider (edn/read-string (slurp (io/file directory "raw/provider.edn")))
        text (str/trim (:text provider))
        fenced (re-matches #"(?s)```(?:json)?\s*\n(.*)\n```" text)
        review (json/read-str (if fenced (second fenced) text))
        _ (assert (= "approve" (get review "verdict")))
        _ (assert (false? (get review "executed_checks")))
        _ (assert (vector? (get review "findings")))
        _ (assert (= :completed (:status provider)))
        events (with-open [r (io/reader (io/file directory "raw/observer-events.edn"))]
                 (mapv edn/read-string (line-seq r)))
        model (first (keep #(when (= "init" (get-in % [:native "subtype"]))
                              (get-in % [:native "model"])) events))
        backup (io/file directory "raw/manifest-before-acceptance.edn")]
    (assert (not (.exists backup)) "Acceptance already recorded; do not overwrite")
    (save! backup original)
    (save! (io/file directory "review.edn") review)
    (save! file (-> original
                   (assoc-in [:outcome :acceptance] :review-accepted)
                   (assoc :authorization {:source :human-current-chat
                              :text "Approve all sends to claude for the session"}
                          :lessons ["lessons.md"]
                          :helpers (into {} (for [name ["prepare-input.clj" "bind-final-head.clj" "accept-review.clj"]]
                                               [name (sha (slurp (io/file directory name)))])))
                   (assoc-in [:executions 0 :observed]
                             {:model model :model-source :native-system-init :effort nil})))
    (prn {:review :approved :findings (count (get review "findings")) :observed-model model})))
