(ns dogfood.finalize-app-trial
  "Explicit caller acceptance selection; original manifests remain local."
  (:require [clojure.edn :as edn] [clojure.data.json :as json]
            [clojure.java.io :as io] [clojure.string :as str] [clojure.walk :as walk]))
(defn read! [p] (edn/read-string (slurp p)))
(defn save! [p value]
  (io/make-parents p)
  (spit p (binding [*print-length* nil *print-level* nil] (str (pr-str value) "\n"))))
(defn review! [p]
  (let [s (str/trim (:text (read! p))) m (re-matches #"(?s)```(?:json)?\s*\n(.*)\n```" s)]
    (json/read-str (if m (second m) s))))
(defn -main []
  (let [base (io/file "dogfood/attempts/015")
        verdict (review! (io/file base "008-acceptance-review/raw/provider.edn"))
        dispositions {"001-park-apps" :accepted-for-integration
                      "002-verification" :checks-passed
                      "003-review" :findings-addressed
                      "004-ref-verification" :superseded-by-provenance-repair
                      "005-final-review" :findings-addressed
                      "006-final-ref-verification" :checks-passed
                      "007-failure-probe" :expected-failure-verified
                      "008-acceptance-review" :review-accepted}]
    (assert (= "approve" (get verdict "verdict")))
    (doseq [[name disposition] dispositions]
      (let [directory (io/file base name) file (io/file directory "attempt.edn")
            original (read! file) observer (io/file directory "raw/observer-events.edn")
            model (when (.isFile observer)
                    (with-open [r (io/reader observer)]
                      (first (keep #(when (= "init" (get-in % [:native "subtype"]))
                                      (get-in % [:native "model"])) (map edn/read-string (line-seq r))))))
            relative (fn [x]
                       (if (and (string? x) (str/starts-with? x (str (.getAbsolutePath directory) "/")))
                         (subs x (inc (count (.getAbsolutePath directory)))) x))
            revised (-> original (assoc-in [:outcome :acceptance] disposition)
                        (update :artifacts #(walk/postwalk relative %)))
            revised (cond-> revised model (assoc-in [:executions 0 :observed :model] model)
                            model (assoc-in [:executions 0 :observed :model-source] :native-system-init))
            revised (if (= name "007-failure-probe")
                      (assoc revised :previous-attempts ["015/005-final-review" "015/006-final-ref-verification"]
                             :public-helper {:path "../006-final-ref-verification/workflow.clj"
                                             :sha256 (get-in original [:helpers "raw/verifier.clj"])}) revised)]
        (assert (= :settled (:phase original)))
        (assert (not (.exists (io/file directory "raw/manifest-before-acceptance.edn"))))
        (save! (io/file directory "raw/manifest-before-acceptance.edn") original)
        (save! file revised)))
    (doseq [name ["003-review" "005-final-review" "008-acceptance-review"]]
      (let [r (review! (io/file base name "raw/provider.edn"))]
        (save! (io/file base name "review.edn")
               {:verdict (keyword (get r "verdict")) :executed-checks? false
                :findings (mapv #(select-keys % ["severity" "file" "line" "problem"]) (get r "findings"))
                :disposition (if (= "approve" (get r "verdict"))
                               "Caller assessed low notes; documented resolutions in lessons.md."
                               "Addressed in later saved attempts; original evidence retained.")})))
    (prn {:attempts (count dispositions) :review :approved :original-manifests-preserved? true})))
