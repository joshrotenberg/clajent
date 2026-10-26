(ns dogfood.recovery-admission-checks
  "Bounded release-helper regression fixtures. Loading is passive."
  (:require [clojure.edn :as edn] [clojure.java.io :as io] [clajent.git :as git]))
(load-file "dogfood/workflows/bind_pr.clj")
(defn rejects? [f] (try (f) false (catch AssertionError _ true)))
(defn shapes! []
  (assert (= [] (dogfood.bind-pr/check-runs! {"check_runs" [] "total_count" 0})))
  (assert (= [] (dogfood.bind-pr/commit-status! {"statuses" [] "total_count" 0 "state" "pending"})))
  (doseq [bad [nil [] {} {"check_runs" nil "total_count" 0}
               {"check_runs" []} {"check_runs" [] "total_count" 1}
               {"check_runs" [{"status" "completed" "conclusion" "failure"}] "total_count" 1}]]
    (assert (rejects? #(dogfood.bind-pr/check-runs! bad))))
  (doseq [bad [nil [] {} {"statuses" []} {"statuses" [] "total_count" 1}
               {"statuses" [{"state" "pending"}] "total_count" 1 "state" "pending"}]]
    (assert (rejects? #(dogfood.bind-pr/commit-status! bad))))
  {:shape-rejections 13 :valid-empty-responses 2})
(defn binding! [verification]
  (let [target (.getCanonicalPath (io/file "."))
        m (edn/read-string (slurp (str verification "/attempt.edn")))
        checked (edn/read-string (slurp (str verification "/raw/root.edn")))
        tested (get-in m [:target :revision]) head (git/resolve-commit target "HEAD")
        binding {:verification verification :tested-candidate-commit tested :reviewed-head head
                 :candidate-files (get-in checked [:value :candidate-files])
                 :protected-tree-sha256 (dogfood.integrate-pr/sha
                                         (git/git target "ls-tree" "-r" tested "--" "src" "test" "examples" "deps.edn" "bb.edn"))
                 :supplied-file-hashes {"dogfood/workflows/review_pr.clj"
                                       (dogfood.integrate-pr/sha (slurp "dogfood/workflows/review_pr.clj"))}}
        check #(dogfood.review-pr/assert-binding! % verification checked target)]
    (assert (= binding (check binding)))
    (doseq [bad [nil (assoc binding :verification "other")
                 (assoc binding :tested-candidate-commit "origin/main")
                 (assoc binding :candidate-files {}) (assoc binding :protected-tree-sha256 "changed")
                 (assoc binding :supplied-file-hashes {"dogfood/workflows/review_pr.clj" "changed"})]]
      (assert (rejects? #(check bad))))
    {:valid-binding true :tamper-rejections 6 :verification verification :head head}))
(defn -main [& [verification output]]
  (let [result (cond-> (shapes!) verification (assoc :binding (binding! verification)))]
    (when output
      (assert (not (.exists (io/file output))))
      (dogfood.integrate-pr/save! output result))
    (prn result)))
