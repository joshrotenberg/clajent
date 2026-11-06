(ns clajent.live-harness-test
  (:require [clajent.live-support :as live]
            [clajent.core :as core]
            [clajent.process-test :as fixture]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

(deftest exact-opt-in-is-required-and-disabled-harness-never-launches
  (is (true? (live/enabled? "1")))
  (doseq [value [nil "" "0" "true" "yes" " 1" "1 " 1 true]]
    (is (false? (live/enabled? value))))
  (with-redefs [live/live-enabled? (constantly false)
                core/start! (fn [& _] (throw (ex-info "Unexpected launch" {:kind :launched})))]
    (doseq [provider [:claude :codex]]
      (is (= :live-tests-disabled
             (try (live/run-smoke! provider)
                  (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))))))

(deftest smoke-plans-are-bounded-and-provider-constraints-are-explicit
  (doseq [provider [:claude :codex]]
    (let [request (live/request provider "/tmp") plan (core/plan request)]
      (is (= provider (:provider request)))
      (is (= 90000 (:timeout-ms request)))
      (is (= live/schema (:output-schema request)))
      (is (= "/tmp" (:cwd plan)))
      (is (not (contains? request :session)))))
  (let [claude (:provider-options (live/request :claude "/tmp"))
        codex (:provider-options (live/request :codex "/tmp"))]
    (is (= [] (:tools claude)))
    (is (= "dontAsk" (:permission-mode claude)))
    (is (= 3 (:max-turns claude)))
    (is (= "read-only" (:sandbox codex)))
    (is (= "never" (:approval-policy codex)))
    (is (= ["multi_agent"] (:disabled-features codex)))))


(deftest provider-selection-is-bounded-and-unknown-input-fails
  (is (= #{:claude :codex} (live/providers [])))
  (is (= #{:claude} (live/providers ["claude"])))
  (is (= #{:codex} (live/providers ["codex"])))
  (doseq [args [["other"] ["claude" "codex"] ["--all"]]]
    (is (= :invalid-input (try (live/providers args)
                              (catch clojure.lang.ExceptionInfo e (:kind (ex-data e))))))))

(deftest disposable-cleanup-does-not-follow-a-directory-symlink
  (fixture/with-fixture [outside {}]
    (fixture/with-fixture [cwd {}]
      (spit (io/file outside "keep.txt") "keep")
      (java.nio.file.Files/createSymbolicLink
       (.toPath (io/file cwd "outside")) (.toPath (io/file outside))
       (make-array java.nio.file.attribute.FileAttribute 0))
      (live/delete-tree! (io/file cwd))
      (is (not (.exists (io/file cwd))))
      (is (= "keep" (slurp (io/file outside "keep.txt")))))))
