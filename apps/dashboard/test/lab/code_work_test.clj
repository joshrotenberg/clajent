(ns lab.code-work-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [lab.code-candidate-test :as fixture]
            [lab.code-work :as work]
            [lab.clajent-project :as storage]))

(def commands {:library/jvm-test {:argv ["/bin/sh" "-c" "test \"$(cat src/a.clj)\" = candidate"]
                                  :timeout-ms 2000 :max-output-bytes 1024}})

(defn run-fixture [configuration f]
  (fixture/fixture
    (fn [{:keys [dir task] :as context}]
      (let [directory (str dir "-work") calls (atom []) stages (atom []) stop (atom false) handle (atom nil)
            start (fn [request _]
                    (swap! calls conj request)
                    (if (= 1 (count @calls))
                      (do (fixture/write! (:cwd request) (or (:changed-path configuration) "src/a.clj") "candidate\n")
                          (delay {:status (or (:worker-status configuration) :completed)
                                  :provider (:provider request) :data {"summary" "Updated the fixture source."}}))
                      (let [retained (:retained (work/read-work directory))]
                        (delay {:status :completed :provider (:provider request)
                                :data (merge {"base" (:base retained) "tree" (:tree retained) "commit" (:commit retained)
                                              "verdict" (or (:verdict configuration) "pass")
                                              "summary" "Synthetic fixture review, no live assessment."
                                              "findings" []}
                                             (:review-fields configuration))}))))
            options {:directory directory :start start :commands (or (:commands configuration) commands)
                     :handle handle :stopped? #(deref stop)
                     :on-state (fn [state] (swap! stages conj (:status state))
                                 (when (= (:stop-at configuration) (:status state)) (reset! stop true)))}
            task (assoc task :provider (or (:provider configuration) :codex))
            result (work/run! task options)]
        (f (assoc context :directory directory :result result :calls @calls :stages @stages :handle @handle))))))

(deftest complete-fixture-is-ready-but-needs-explicit-acceptance
  (doseq [provider [:codex :claude]]
    (run-fixture {:provider provider}
      (fn [{:keys [repo base result calls stages directory handle]}]
        (is (= :ready (:status result)))
        (is (= [provider (if (= provider :codex) :claude :codex)] (mapv :provider calls)))
        (is (= [:worker :review] (mapv :role (:calls result))))
        (is (= #{:preparing :working :checking :reviewing :ready} (set stages)))
        (is (nil? handle))
        (is (= base (fixture/git repo "rev-parse" "HEAD")))
        (is (= "" (fixture/git repo "status" "--porcelain")))
        (is (= "" (fixture/git repo "for-each-ref" "refs/clajent/accepted/")))
        (is (.exists (io/file directory "worker-result.edn")))
        (is (.exists (io/file directory "review-result.edn")))
        (let [accepted (work/decide! directory :accept commands)]
          (is (= :accepted (:status accepted)))
          (is (= (get-in result [:retained :commit]) (fixture/git repo "rev-parse" (get-in accepted [:accepted :ref]))))
          (is (= base (fixture/git repo "rev-parse" "HEAD")))
          (is (= :not-ready (fixture/reason #(work/decide! directory :accept commands)))))))))

(deftest failed-worker-and-outside-scope-effects-never-start-review
  (doseq [configuration [{:worker-status :failed} {:changed-path "outside.txt"}]]
    (run-fixture configuration
      (fn [{:keys [result calls directory]}]
        (is (= :failed (:status result)))
        (is (= 1 (count calls)))
        (is (.exists (io/file directory "worker")))
        (is (not (.exists (io/file directory "review-result.edn"))))))))

(deftest failed-caller-check-never-starts-review
  (run-fixture {:commands {:library/jvm-test {:argv ["/bin/sh" "-c" "exit 5"] :timeout-ms 1000 :max-output-bytes 100}}}
    (fn [{:keys [result calls]}]
      (is (= :failed (:status result)))
      (is (= :invalid-check-evidence (get-in result [:error :reason])))
      (is (= 5 (get-in result [:checks :checks 0 :exit])))
      (is (= 1 (count calls))))))

(deftest reviews-are-locally-validated-and-cannot-auto-accept
  (doseq [[configuration status reason] [[{:verdict "changes-needed"} :changes-needed nil]
                                         [{:review-fields {"tree" "not-the-candidate"}} :failed :invalid-review]
                                         [{:review-fields {"extra" true}} :failed :invalid-review]]]
    (run-fixture configuration
      (fn [{:keys [repo result calls directory]}]
        (is (= status (:status result)))
        (is (= reason (get-in result [:error :reason])))
        (when reason (is (nil? (:review result))))
        (is (= 2 (count calls)))
        (is (= "" (fixture/git repo "for-each-ref" "refs/clajent/accepted/")))
        (is (= :not-ready (fixture/reason #(work/decide! directory :accept commands))))))))

(deftest user-rejection-does-not-change-source-or-delete-evidence
  (run-fixture {}
    (fn [{:keys [repo directory base]}]
      (is (= :rejected (:status (work/decide! directory :reject commands))))
      (is (= base (fixture/git repo "rev-parse" "HEAD")))
      (is (.exists (io/file directory "worker")))
      (is (= "" (fixture/git repo "for-each-ref" "refs/clajent/accepted/"))))))

(deftest stale-or-dirty-target-cannot-be-accepted
  (doseq [change [:dirty :advanced]]
    (run-fixture {}
      (fn [{:keys [repo result directory]}]
        (fixture/write! repo "outside.txt" "newer work\n")
        (when (= change :advanced)
          (fixture/git repo "add" "outside.txt") (fixture/git repo "commit" "-qm" "new target"))
        (is (= :acceptance-failed (:status (work/decide! directory :accept commands))))
        (is (= "" (fixture/git repo "for-each-ref" "refs/clajent/accepted/")))
        (is (= "newer work\n" (slurp (io/file repo "outside.txt"))))))))

(deftest stop-and-restart-do-not-admit-another-turn
  (run-fixture {:stop-at :checking}
    (fn [{:keys [result directory calls]}]
      (is (= :failed (:status result)))
      (is (= :stopped (get-in result [:error :reason])))
      (is (= 1 (count calls)))
      (spit (io/file directory "work.edn") (pr-str (assoc result :status :reviewing)))
      (is (= :interrupted (:status (work/read-work directory))))
      (is (= :reviewing (:status (edn/read-string (slurp (io/file directory "work.edn")))))))))

(deftest default-live-starter-is-disabled-before-filesystem-effects
  (fixture/fixture
    (fn [{:keys [dir task]}]
      (let [directory (str dir "-not-started")]
        (is (= :execution-disabled (fixture/reason #(work/run! task {:directory directory}))))
        (is (not (.exists (io/file directory))))))))

(deftest throwing-turn-waits-preserve-the-owned-handle-and-block-readiness
  (fixture/fixture
    (fn [{:keys [dir task]}]
      (let [directory (str dir "-unknown") handle (atom nil) cancels (atom 0)
            turn (reify clojure.lang.IDeref
                   (deref [_] (throw (ex-info "Synthetic wait failure while process is still active" {}))))
            result (work/run! task {:directory directory :handle handle :start (fn [_ _] turn)
                                   :cancel (fn [_] (swap! cancels inc))})]
        (is (= :interrupted (:status result)))
        (is (true? (:owned-turn-unsettled? result)))
        (is (identical? turn @handle))
        (is (= 1 @cancels))
        (is (= :admitted (get-in result [:calls 0 :status])))
        (is (= :interrupted (:status (work/read-work directory))))
        (is (= :not-ready (fixture/reason #(work/decide! directory :accept commands))))))))

(deftest a-ref-written-before-save-failure-is-an-unknown-acceptance
  (run-fixture {}
    (fn [{:keys [repo directory]}]
      (let [save storage/save!
            result (with-redefs [storage/save! (fn [path state]
                                               (if (= :accepted (:status state))
                                                 (throw (ex-info "Synthetic save failure after Git write" {}))
                                                 (save path state)))]
                     (work/decide! directory :accept commands))]
        (is (= :acceptance-unknown (:status result)))
        (is (seq (fixture/git repo "rev-parse" (:acceptance-ref-intent result))))
        (is (= :not-ready (fixture/reason #(work/decide! directory :accept commands))))))))
