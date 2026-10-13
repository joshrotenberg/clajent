(ns lab.code-checks-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [lab.code-candidate :as candidate]
            [lab.code-candidate-test :as fixture]
            [lab.code-checks :as checks]))

(defn check-fixture [f]
  (fixture/fixture
   (fn [{:keys [dir task] :as context}]
     (let [source (candidate/prepare! task)]
       (fixture/write! dir "src/a.clj" "candidate\n")
       (fixture/write! dir "cache/not-source" "worker cache\n")
       (f (assoc context :source source
                 :retained (candidate/retain! source (candidate/capture! source))
                 :options {:directory (str dir "-verification")
                           :evidence-directory (str dir "-checks")}))))))

(defn command [script]
  {:argv ["/bin/sh" "-c" script] :timeout-ms 2000 :max-output-bytes 1024})

(defn run-checks! [source retained options catalog]
  (assoc (checks/run! source retained options catalog) :fixture-catalog catalog))
(defn assert-passed! [source retained evidence]
  (checks/assert-passed! source retained evidence (:fixture-catalog evidence)))

(deftest retained-candidate-is-reachable-and-checks-run-against-exact-source
  (check-fixture
   (fn [{:keys [repo dir base source retained options]}]
     (is (= (:commit retained) (fixture/git repo "rev-parse" (:ref retained))))
     (is (= (:tree retained) (fixture/git repo "rev-parse" (str (:commit retained) "^{tree}"))))
     (is (= base (fixture/git dir "rev-parse" "HEAD")))
     (let [result (run-checks! source retained options
                              {:library/jvm-test (command "test ! -e cache/not-source && test \"$(cat src/a.clj)\" = candidate && printf 'checked\\n'")})]
       (is (= :passed (:status result)))
       (is (= (:commit retained) (fixture/git (:directory options) "rev-parse" "HEAD")))
       (is (= ["/bin/sh" "-c" "test ! -e cache/not-source && test \"$(cat src/a.clj)\" = candidate && printf 'checked\\n'"]
              (get-in result [:checks 0 :argv])))
       (is (= "checked\n" (slurp (get-in result [:checks 0 :log]))))
       (is (.exists (io/file (:evidence-directory options) "checks.edn")))
       (is (= result (assert-passed! source retained result)))
       (is (= "" (fixture/git repo "status" "--porcelain")))))))

(deftest failed-check-stops-before-next-and-retains-evidence
  (check-fixture
   (fn [{:keys [source retained options]}]
     (let [source (assoc-in source [:task :checks] [:library/jvm-test :library/bb-test])
           result (run-checks! source retained options
                              {:library/jvm-test (command "printf failure >&2; exit 7")
                               :library/bb-test (command "touch SHOULD_NOT_RUN")})]
       (is (= :failed (:status result)))
       (is (= 7 (get-in result [:checks 0 :exit])))
       (is (= 1 (count (:checks result))))
       (is (= "failure" (slurp (get-in result [:checks 0 :log]))))
       (is (not (.exists (io/file (:directory options) "SHOULD_NOT_RUN"))))
       (is (= :invalid-check-evidence (fixture/reason #(assert-passed! source retained result))))))))

(deftest check-source-mutation-invalidates-zero-exit
  (check-fixture
   (fn [{:keys [source retained options]}]
     (let [result (run-checks! source retained options {:library/jvm-test (command "printf changed > src/a.clj")})]
       (is (= :failed (:status result)))
       (is (= :passed (get-in result [:checks 0 :status])))
       (is (= :mutated (get-in result [:checks 0 :source-after])))
       (is (= :invalid-check-evidence (fixture/reason #(assert-passed! source retained result))))))))

(deftest stale-original-source-rejects-before-running
  (check-fixture
   (fn [{:keys [dir source retained options]}]
     (fixture/write! dir "src/a.clj" "edited after capture\n")
     (is (= :stale-candidate (fixture/reason #(run-checks! source retained options {:library/jvm-test (command "exit 0")}))))
     (is (not (.exists (io/file (:directory options))))))))

(deftest passed-evidence-is-invalidated-by-log-or-checkout-mutation
  (doseq [kind [:log :checkout :original :ref]]
    (check-fixture
     (fn [{:keys [repo dir source retained options]}]
       (let [result (run-checks! source retained options {:library/jvm-test (command "printf pass")})]
         (case kind
           :log (spit (get-in result [:checks 0 :log]) "rewritten")
           :checkout (fixture/write! (:directory options) "src/a.clj" "later")
           :original (fixture/write! dir "src/a.clj" "later")
           :ref (fixture/git repo "update-ref" (:ref retained) (:base retained)))
         (is (#{:invalid-check-evidence :stale-candidate :invalid-retention}
               (fixture/reason #(assert-passed! source retained result)))))))))

(deftest bounds-stop-a-check-and-never-mark-it-passed
  (doseq [[script opts expected] [["sleep 10" {:timeout-ms 75} :timed-out]
                                 ["while :; do printf '0123456789'; done" {:max-output-bytes 97} :output-limit]
                                 ["exit 9" {} :failed]]]
    (check-fixture
     (fn [{:keys [source retained options]}]
       (let [started (System/nanoTime)
             result (run-checks! source retained options {:library/jvm-test (merge (command script) opts)})
             check (first (:checks result))]
         (is (= :failed (:status result)))
         (is (= expected (:status check)))
         (is (<= (.length (io/file (:log check))) (:max-output-bytes check)))
         (is (false? (get-in check [:cleanup :root-alive?])))
         (is (< (/ (- (System/nanoTime) started) 1e6) 5000)))))))

(deftest missing-command-is-a-retained-failure
  (check-fixture
   (fn [{:keys [source retained options]}]
     (let [result (run-checks! source retained options
                              {:library/jvm-test {:argv ["/no/such/clajent-fixture-command"] :timeout-ms 100 :max-output-bytes 32}})]
       (is (= :failed (:status result)))
       (is (= :start-failed (get-in result [:checks 0 :status])))
       (is (.exists (io/file (get-in result [:checks 0 :log]))))))))

(deftest ignored-check-outputs-are-allowed-but-not-part-of-retained-tree
  (check-fixture
   (fn [{:keys [source retained options]}]
     (let [result (run-checks! source retained options
                              {:library/jvm-test (assoc (command "mkdir cache; printf output > cache/generated") :output-paths ["cache/"])})]
       (is (= :passed (:status result)))
       (is (= result (assert-passed! source retained result)))
       (is (= ["cache/generated"] (:ignored-paths (candidate/capture! (:checkout result)))))))))

(deftest evidence-cannot-substitute-a-different-clean-checkout
  (check-fixture
   (fn [{:keys [task dir source retained options]}]
     (let [result (run-checks! source retained options {:library/jvm-test (command "exit 0")})
           other (candidate/prepare! (assoc task :directory (str dir "-wrong-base")))]
       (is (= :invalid-check-evidence
              (fixture/reason #(assert-passed! source retained (assoc result :checkout other)))))
       (is (= :invalid-check-evidence
              (fixture/reason #(assert-passed! source retained
                                                     (assoc-in result [:checks 0 :source-after] :mutated)))))))))

(deftest new-self-ignoring-source-is-not-a-build-output
  (check-fixture
   (fn [{:keys [source retained options]}]
     (let [result (run-checks! source retained options
                              {:library/jvm-test (command "printf '*\\n' > src/.gitignore; printf unexpected > src/hidden.clj")})]
       (is (= :failed (:status result)))
       (is (= :mutated (get-in result [:checks 0 :source-after])))
       (is (= :invalid-check-evidence (fixture/reason #(assert-passed! source retained result))))))))

(deftest evidence-must-match-the-current-caller-command-catalog
  (check-fixture
   (fn [{:keys [source retained options]}]
     (let [result (run-checks! source retained options {:library/jvm-test (command "exit 0")})]
       (is (= :invalid-check-evidence
              (fixture/reason #(checks/assert-passed! source retained result))))
       (is (= :invalid-check-evidence
              (fixture/reason #(checks/assert-passed! source retained result
                         {:library/jvm-test (assoc (command "exit 0") :timeout-ms 5000)}))))))))

(deftest verification-and-evidence-directories-cannot-overlap-checkouts
  (check-fixture
   (fn [{:keys [repo dir source retained options]}]
     (doseq [options [(assoc options :evidence-directory (str repo "/checks"))
                      (assoc options :evidence-directory (str dir "/checks"))
                      (assoc options :directory (str dir "/verification"))
                      (assoc options :evidence-directory (str (:directory options) "/checks"))
                      (assoc options :directory (str (:evidence-directory options) "/checkout"))]]
       (is (= :invalid-directory
              (fixture/reason #(run-checks! source retained options {:library/jvm-test (command "exit 0")})))))
     (is (= "" (fixture/git repo "status" "--porcelain"))))))
