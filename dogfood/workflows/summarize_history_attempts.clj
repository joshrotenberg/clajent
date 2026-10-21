(ns dogfood.summarize-history-attempts
  "Explicit caller selection of public outcomes; preserves original local manifests."
  (:require [clojure.edn :as edn]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [clojure.walk :as walk])
  (:import (java.security MessageDigest)))

(defn sha [s]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String s "UTF-8")))))
(defn read! [p] (edn/read-string (slurp p :encoding "UTF-8")))
(defn save! [p x]
  (io/make-parents p)
  (binding [*print-length* nil *print-level* nil]
    (spit p (with-out-str (pp/pprint x)) :encoding "UTF-8")))

(defn -main []
  (let [root (io/file "dogfood/attempts/005")
        dispositions {"001-implement" :superseded-by-repair
                      "002-integration" :superseded-by-repair
                      "003-review" :finding-confirmed
                      "004-roundtrip-reproduction" :defect-confirmed
                      "004b-jvm-roundtrip" :defect-confirmed
                      "005-repair-roundtrip" :accepted-for-pr
                      "006-roundtrip-validation" :repair-verified
                      "007-final-review" :review-accepted}
        first-review (json/read-str (:text (read! (io/file root "003-review/raw/provider.edn"))))
        final-review (json/read-str (:text (read! (io/file root "007-final-review/raw/provider.edn"))))
        final-checks (last (read! (io/file root "005-repair-roundtrip/checks.edn")))]
    (assert (= "changes-requested" (get first-review "verdict")))
    (assert (= "approve" (get final-review "verdict")))
    (assert (:passed? final-checks))
    (doseq [[path expected] (:candidate-files final-checks)
            :when (str/ends-with? path ".clj")]
      (assert (= expected (sha (slurp path :encoding "UTF-8"))) path))
    (doseq [[name acceptance] dispositions]
      (let [directory (io/file root name)
            file (io/file directory "attempt.edn")
            original (read! file)
            _ (assert (= :settled (:phase original)) name)
            _ (assert (= (get-in original [:intent :workflow-sha256])
                         (sha (slurp (io/file directory "workflow.clj") :encoding "UTF-8"))) name)
            raw (io/file directory "raw")
            observer (io/file raw "observer-events.edn")
            reported-models (when (.isFile observer)
                              (with-open [reader (io/reader observer)]
                                (->> (line-seq reader) (map edn/read-string)
                                     (keep #(when (= "init" (get-in % [:native "subtype"]))
                                              (get-in % [:native "model"]))) distinct vec)))
            relative (fn [x]
                       (if (and (string? x) (str/starts-with? x (str (.getAbsolutePath directory) "/")))
                         (subs x (inc (count (.getAbsolutePath directory)))) x))
            revised (-> original
                        (assoc-in [:outcome :acceptance] acceptance)
                        (assoc-in [:outcome :integration] :not-merged)
                        (assoc :lessons ["lessons.md"])
                        (update :artifacts #(walk/postwalk relative %)))
            revised (if (= 1 (count reported-models))
                      (-> revised (assoc-in [:executions 0 :observed :model] (first reported-models))
                          (assoc-in [:executions 0 :observed :model-source] :native-system-init)) revised)]
        (when-not (.exists (io/file raw "manifest-before-acceptance.edn"))
          (save! (io/file raw "manifest-before-acceptance.edn") original))
        (save! file revised)))
    (save! (io/file root "003-review/review.edn")
           {:verdict :changes-requested :findings 1 :independently-confirmed? true
            :finding "Admitted printable data could publish without a strict equal round trip."
            :reproductions ["005/004-roundtrip-reproduction" "005/004b-jvm-roundtrip"]
            :result-sha256 (sha (slurp (io/file root "003-review/raw/provider.edn")))})
    (save! (io/file root "007-final-review/review.edn")
           {:verdict :approve :blocking-findings 0 :documentation-findings 2
            :resolution "Documented CharacterCodingException and Clojure equality/type canonicalization."
            :runtime-unchanged-after-checks? true
            :result-sha256 (sha (slurp (io/file root "007-final-review/raw/provider.edn")))})
    (let [selected (first (:skills (read! (io/file root "007-final-review/attempt.edn"))))]
      (assert (= (:sha256 selected) (sha (slurp "dogfood/skills/versions/clajent/history/1.edn")))))
    (prn {:attempts (count dispositions) :final-checks :passed :final-review :approved
          :runtime-hashes-unchanged? true :historical-skill-preserved? true})))
