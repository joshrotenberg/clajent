(ns dogfood.probe-ref-failure
  "Verify failed host checks never publish a passing acceptance label."
  (:require [clajent.git :as git] [clojure.java.io :as io] [clojure.edn :as edn]))
(def source-path *file*)
(load-file (.getCanonicalPath (io/file (.getParentFile (io/file source-path)) "verify_app_refs.clj")))
(in-ns 'dogfood.probe-ref-failure)
(defn -main [target library-root attempt-dir]
  (let [original @#'git/resolve-commit
        error (try
                (with-redefs [git/resolve-commit
                              (fn [cwd ref]
                                (if (= ref "origin/dashboard-code-work")
                                  "0000000000000000000000000000000000000000"
                                  (original cwd ref)))]
                  (dogfood.verify-app-refs/-main target library-root attempt-dir))
                nil (catch AssertionError e e))
        directory (io/file attempt-dir)
        manifest-file (io/file directory "attempt.edn")
        manifest (edn/read-string (slurp manifest-file))
        source (slurp source-path)
        helper (slurp (io/file directory "workflow.clj"))]
    (assert error "Injected mismatch did not fail")
    (assert (= :failed (get-in manifest [:outcome :host])))
    (assert (= :checks-failed (get-in manifest [:outcome :acceptance])))
    ;; Keep the generated verifier copy, then make this actual injection wrapper primary.
    (spit (io/file directory "raw/verifier.clj") helper)
    (spit (io/file directory "workflow.clj") source)
    (dogfood.verify-app-refs/save!
     manifest-file
     (-> manifest
         (assoc-in [:intent :goal] "Inject a read-only ref mismatch and verify failed acceptance labeling")
         (assoc-in [:intent :workflow-sha256] (dogfood.verify-app-refs/sha source))
         (assoc :helpers {"raw/verifier.clj" (dogfood.verify-app-refs/sha helper)}
                :injection {:ref "origin/dashboard-code-work" :read-only? true}
                :probe {:expected-failure? true :verified? true})))
    (prn {:expected-host :failed :actual-host :failed :acceptance :checks-failed
          :probe-passed? true :git-mutations? false})))
