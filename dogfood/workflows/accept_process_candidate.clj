(ns dogfood.accept-process-candidate
  "Bind the actual committed verification tree before accepting a model review."
  (:require [clojure.edn :as edn] [clojure.java.io :as io] [clajent.git :as git]))
(load-file "dogfood/workflows/review_pr.clj")
(defn -main [review verification]
  (let [target (.getCanonicalPath (io/file "."))
        manifest (edn/read-string (slurp (str verification "/attempt.edn") :encoding "UTF-8"))
        tested (get-in manifest [:target :revision]) head (git/resolve-commit target "HEAD")
        tree #(git/git target "ls-tree" "-r" % "--" "src" "test" "examples" "deps.edn" "bb.edn")
        tested-tree (tree tested) output (io/file review "verification-tree-binding.edn")]
    (assert (= tested-tree (tree head)) "Actual tested commit path/blob/mode set changed")
    (assert (not (.exists output)))
    (dogfood.integrate-pr/save! output
      {:verification verification :actual-tested-commit tested :accepted-commit head
       :tree-sha256 (dogfood.integrate-pr/sha tested-tree) :exact-tree-identical? true})
    (dogfood.review-pr/accept! review verification)))
