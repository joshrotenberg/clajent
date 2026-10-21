(ns dogfood.bind-pr
  "Fresh final-head admission proof; never overwrites an earlier receipt."
  (:require [clajent.git :as git] [clajent.gh :as gh]
            [clojure.edn :as edn] [clojure.java.io :as io])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))
(load-file "dogfood/workflows/integrate_pr.clj")
(defn -main [pr verification review-directory output]
  (let [target (.getCanonicalPath (io/file "."))
        m (edn/read-string (slurp (str verification "/attempt.edn")))
        root (edn/read-string (slurp (str verification "/raw/root.edn")))
        input (edn/read-string (slurp (str verification "/inputs.edn")))
        review (edn/read-string (slurp (str review-directory "/attempt.edn")))
        binding (edn/read-string (slurp (str review-directory "/source-binding.edn")))
        tested (get-in m [:target :revision])
        head (git/resolve-commit target "HEAD")
        base (git/resolve-commit target "origin/main")
        tree #(git/git target "ls-tree" "-r" % "--" "src" "test" "examples" "deps.edn" "bb.edn")
        options {:cwd target :repo "joshrotenberg/clajent"}
        remote (gh/pr-view pr (assoc options :fields [:number :state :isDraft :headRefOid
                                                       :baseRefName :mergeable :mergeStateStatus]))
        checks (gh/pr-checks pr options)
        runs (gh/api (str "repos/joshrotenberg/clajent/commits/" head "/check-runs")
                     (assoc options :method "GET"))]
    (assert (= :completed (:status root)))
    (assert (= :checks-passed (get-in root [:value :state])))
    (assert (= :review-accepted (get-in review [:outcome :acceptance])))
    (assert (= (:accepted-source binding) (get-in root [:value :candidate-files])
               (dogfood.integrate-pr/fingerprints target)))
    (assert (= (tree tested) (tree head)) "Tested blob/path/mode set changed")
    (assert (= base (:base input)))
    (assert (= head (get remote "headRefOid")))
    (assert (= "main" (get remote "baseRefName")))
    (assert (= "OPEN" (get remote "state")))
    (assert (false? (get remote "isDraft")))
    (assert (= "MERGEABLE" (get remote "mergeable")))
    (assert (= "CLEAN" (get remote "mergeStateStatus")))
    (assert (#{:none :pass} (:state checks)))
    (assert (every? #(and (= "completed" (get % "status"))
                         (contains? #{"success" "neutral" "skipped"} (get % "conclusion")))
                    (get runs "check_runs")))
    (assert (empty? (git/git target "ls-files" "apps")))
    (assert (empty? (:changes (git/status target))))
    (io/make-parents output)
    (Files/createFile (.toPath (io/file output)) (make-array FileAttribute 0))
    (dogfood.integrate-pr/save! output
      {:pull-request pr :head head :base base :tested tested
       :source-file-count (count (:accepted-source binding)) :tree-identical? true
       :remote remote :checks checks :check-runs (get runs "check_runs")})
    (prn {:merge-admitted pr :head head :base base})))
