(ns dogfood.summarize-history-queries
  "Explicit acceptance selection for the query batch; original manifests stay local."
  (:require [clojure.edn :as edn]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [clojure.walk :as walk])
  (:import [java.security MessageDigest]))

(def source-path *file*)
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn read! [file] (edn/read-string {:readers {}} (slurp file :encoding "UTF-8")))
(defn save! [file value]
  (io/make-parents file)
  (spit file (binding [*print-length* nil *print-level* nil] (with-out-str (pprint/pprint value))) :encoding "UTF-8"))
(defn review-data [file]
  (let [text (str/trim (:text (read! file)))
        fenced (re-matches #"(?s)```(?:json)?\s*\n(.*)\n```" text)]
    (json/read-str (if fenced (second fenced) text))))

(defn -main []
  (let [root (io/file "dogfood/attempts/005")
        source (slurp source-path)
        dispositions {"008-query-implement" :superseded-by-contract-repair
                      "008b-root-probe" :finding-confirmed
                      "008b-jvm-root-probe" :finding-confirmed
                      "008c-root-repair" :superseded-by-review-repair
                      "008d-root-validation" :repair-verified
                      "008d-jvm-root-validation" :repair-verified
                      "009-query-acceptance" :checks-passed
                      "010-query-review" :findings-confirmed
                      "011-review-reproduction" :findings-partially-reproduced
                      "011b-case-reproduction" :findings-confirmed
                      "012-review-repair" :accepted-for-pr
                      "013-review-validation" :repair-verified
                      "014-query-validation" :checks-passed
                      "015-final-query-review" :review-accepted}
        review-file (io/file root "015-final-query-review/raw/provider.edn")
        review (review-data review-file)
        first-review (review-data (io/file root "010-query-review/raw/provider.edn"))
        checks (last (read! (io/file root "012-review-repair/checks.edn")))
        query-checks (read! (io/file root "014-query-validation/checks.edn"))]
    (assert (= "changes-requested" (get first-review "verdict")))
    (assert (= "approve" (get review "verdict")))
    (assert (= 2 (count (get review "findings"))))
    (assert (every? #(= "low" (get % "severity")) (get review "findings")))
    (assert (:passed? checks))
    (assert (= :completed (:host query-checks)))
    ;; The approved runtime is unchanged; one documented low review point changes docs only.
    (doseq [[path expected] (:candidate-files checks) :when (not= path "docs/HISTORY.md")]
      (assert (= expected (sha (slurp path))) path))
    (doseq [name (keys dispositions)]
      (let [file (io/file root name "attempt.edn") m (read! file)]
        (assert (= :settled (:phase m)) name)
        (assert (nil? (:curation m)) name)
        (assert (= (get-in m [:intent :workflow-sha256]) (sha (slurp (io/file root name "workflow.clj")))) name)))
    (doseq [[name disposition] dispositions]
      (let [directory (io/file root name)
            file (io/file directory "attempt.edn")
            original (read! file)
            raw (io/file directory "raw")
            observer (io/file raw "observer-events.edn")
            models (when (.isFile observer)
                     (with-open [reader (io/reader observer)]
                       (->> (line-seq reader) (map edn/read-string)
                            (keep #(when (= "init" (get-in % [:native "subtype"]))
                                     (get-in % [:native "model"]))) distinct vec)))
            relative (fn [value]
                       (if (and (string? value) (str/starts-with? value (str (.getAbsolutePath directory) "/")))
                         (subs value (inc (count (.getAbsolutePath directory)))) value))
            revised (-> original
                        (assoc-in [:outcome :acceptance] disposition)
                        (assoc-in [:outcome :integration] :not-merged)
                        (assoc :lessons ["lessons.md"]
                               :curation {:source-ref "raw/curation.clj" :source-sha256 (sha source)})
                        (update :artifacts #(walk/postwalk relative %)))
            revised (if (= 1 (count models))
                      (-> revised
                          (assoc-in [:executions 0 :observed :model] (first models))
                          (assoc-in [:executions 0 :observed :model-source] :native-system-init)) revised)]
        (save! (io/file raw "manifest-before-acceptance.edn") original)
        (spit (io/file raw "curation.clj") source)
        (save! file revised)))
    (save! (io/file root "010-query-review/review.edn")
           {:verdict :changes-requested :findings 3 :independently-confirmed? true
            :finding-kinds [:nested-edn-identity :dangling-root-consistency :case-variant-filename]
            :reproductions ["005/011-review-reproduction" "005/011b-case-reproduction"]
            :result-sha256 (sha (slurp (io/file root "010-query-review/raw/provider.edn")))})
    (save! (io/file root "015-final-query-review/review.edn")
           {:verdict :approve :blocking-findings 0 :documentation-findings 1 :optional-test-suggestions 1
            :resolutions ["Clarified exact lookup follows filesystem case rules; query detects noncanonical entry spelling."
                          "Kept real deep-nesting assertion portable; injected overflow test and isolated JVM/BB receipts establish specific behavior."]
            :documentation-change {"docs/HISTORY.md" {:checked-sha256 (get-in checks [:candidate-files "docs/HISTORY.md"])
                                                      :accepted-sha256 (sha (slurp "docs/HISTORY.md"))}}
            :executed-checks? false
            :caller-checks-passed? true :query-evidence-passed? true
            :runtime-tests-example-guidance-workflows-unchanged? true
            :result-sha256 (sha (slurp review-file))})
    (prn {:attempts (count dispositions) :review :approved :checks :passed
          :runtime-files-unchanged? true :documentation-clarified? true :original-manifests-preserved? true})))
