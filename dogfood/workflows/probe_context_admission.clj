(ns dogfood.probe-context-admission
  "Controlled negative check of actual acceptance; loading is passive."
  (:require [clojure.java.io :as io] [clojure.string :as str])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))
(load-file "dogfood/workflows/review_pr.clj")
(defn -main [review verification output]
  (let [probe (io/file "src/clajent/context-admission-probe.edn")
        sentinel "{:synthetic :untracked-admission-probe}\n"
        manifest (io/file review "attempt.edn")
        before (slurp manifest :encoding "UTF-8")
        binding (io/file review "source-binding.edn")]
    (assert (not (.exists binding)))
    (assert (not (.exists (io/file output))))
    (Files/createFile (.toPath probe) (make-array FileAttribute 0))
    (try
      (spit probe sentinel :encoding "UTF-8")
      (let [error (try (dogfood.review-pr/accept! review verification) nil
                       (catch AssertionError e e))]
        (assert (and error (str/includes? (.getMessage error) "Untracked source"))
                "Acceptance must reject the untracked source before any evidence mutation")
        (assert (= before (slurp manifest :encoding "UTF-8"))))
      (assert (not (.exists binding)))
      (finally
        (assert (= sentinel (slurp probe :encoding "UTF-8")) "Do not remove unexpected contents")
        (Files/delete (.toPath probe))))
    (dogfood.integrate-pr/save! output
      {:untracked-source-rejected? true :manifest-unchanged? true :binding-not-created? true
       :synthetic-file-removed? (not (.exists probe))
       :helper-sha256 (dogfood.integrate-pr/sha (slurp "dogfood/workflows/review_pr.clj" :encoding "UTF-8"))})
    (prn {:negative-admission-check :passed})))
