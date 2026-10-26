(ns dogfood.witness-recovery-admission
  "Byte-bound supplemental evidence for this PR22 delivery. Loading is passive."
  (:require [clojure.java.io :as io]))
(load-file "dogfood/workflows/recovery_admission_checks.clj")
(def paths ["dogfood/workflows/bind_pr.clj" "dogfood/workflows/review_pr.clj"
            "dogfood/workflows/recovery_admission_checks.clj" "src/clajent/gh.clj"
            "dogfood/attempts/009/049-caller-steered-host-delivery/raw/admission-entry.clj"])
(defn hashes [] (into {} (map (fn [p] [p (dogfood.integrate-pr/sha (slurp p))]) paths)))
(defn -main [output]
  (let [before (hashes)
        shapes (dogfood.recovery-admission-checks/shapes!)
        source-binding (dogfood.recovery-admission-checks/binding! "dogfood/attempts/009/045-verification")
        guard? (binding [*assert* false]
                 (try (load-file "dogfood/attempts/009/049-caller-steered-host-delivery/raw/admission-entry.clj") false
                      (catch Throwable e
                        (loop [cause e]
                          (cond (= :assertions-required (:kind (ex-data cause))) true
                                (.getCause ^Throwable cause) (recur (.getCause ^Throwable cause))
                                :else false)))))
        result {:shapes shapes :binding source-binding :helper-sha256 before
                :assertions-enabled? *assert* :assertion-disabled-preload-rejected? guard?
                :runtime (if (System/getProperty "babashka.version") :bb :jvm)}]
    (assert guard?)
    (assert (= before (hashes)))
    (assert (not (.exists (io/file output))))
    (dogfood.integrate-pr/save! output result)
    (prn result)))
