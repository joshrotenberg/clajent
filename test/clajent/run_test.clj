(ns clajent.run-test
  (:require [clajent.internal.data :as data]
            [clajent.internal.process :as process]
            [clajent.process-test :as fixture]
            [clajent.run :as run]
            [clajent.task :as task]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:dynamic *flavor* :default)

(defn collect [handle]
  (let [result (run/await handle 5000)]
    (when (= :pending (:status result))
      (run/cancel! handle)
      (throw (ex-info "Fixture workflow did not settle" {})))
    result))

(defn wait-for [f]
  (let [deadline (+ (System/nanoTime) 5000000000)]
    (loop []
      (or (f) (if (< (System/nanoTime) deadline)
                (do (Thread/sleep 2) (recur))
                (throw (ex-info "Fixture observation did not arrive" {})))))))

(deftest nested-tasks-return-values-and-record-relationships
  (let [handle (run/start! {:name "nested" :input {:issue 101}}
                          (fn [ctx]
                            (task/run! ctx {:key [:issue 101]}
                                       (fn [ctx]
                                         (let [plan (task/run! ctx {:key :plan} (fn [_] {:steps [1 2]}))]
                                           (run/emit! ctx :planned plan)
                                           (task/run! ctx {:key :implement} (fn [_] {:plan plan :changed true})))))))
        result (collect handle)
        tasks (vals (:tasks result))
        parent (first (filter #(nil? (:parent-id %)) tasks))]
    (is (= :completed (:status result)))
    (is (= {:plan {:steps [1 2]} :changed true} (:value result)))
    (is (= 3 (count tasks)))
    (is (= #{:completed} (set (map :status tasks))))
    (is (= #{[[:issue 101]] [[:issue 101] :plan] [[:issue 101] :implement]} (set (map :path tasks))))
    (is (= #{(:id parent)} (set (keep :parent-id tasks))))
    (is (data/edn-data? result))
    (is (= result (run/snapshot handle)))
    (is (false? (run/cancel! handle)))))

(deftest timed-wait-keeps-original-work-running
  (let [entered (promise) release (promise)
        handle (run/start! {:name "wait"} (fn [_] (deliver entered true) @release))]
    (try
      (is (= true (deref entered 5000 ::missing)))
      (is (= :pending (:status (run/await handle 0))))
      (is (false? (:cancel-requested? (run/snapshot handle))))
      (deliver release {:answer 42})
      (is (= {:answer 42} (:value (collect handle))))
      (is (= @handle (run/await handle 0)))
      (finally (deliver release nil) (run/cancel! handle)))))

(deftest bounded-map-joins-workers-preserves-order-and-dynamic-bindings
  (let [ready (promise) release (promise) active (atom 0) peak (atom 0) calls (atom [])
        handle (binding [*flavor* :inherited]
                 (run/start! {:name "parallel"}
                             (fn [ctx]
                               (task/map! ctx {:concurrency 2}
                                          (fn [ctx n]
                                            (task/run! ctx {:key n}
                                                       (fn [_]
                                                         (swap! calls conj n)
                                                         (swap! peak max (swap! active inc))
                                                         (when (= 2 @active) (deliver ready true))
                                                         (try @release [n *flavor*]
                                                              (finally (swap! active dec))))))
                                          [0 1 2 3 4]))))]
    (try
      (is (= true (deref ready 5000 ::missing)))
      (is (= 2 (count @calls)))
      (is (= :pending (:status (run/await handle 0))))
      (deliver release true)
      (is (= (mapv #(vector % :inherited) (range 5)) (:value (collect handle))))
      (is (= 2 @peak))
      (is (zero? @active))
      (finally (deliver release true) (run/cancel! handle)))))

(deftest map-failure-stops-admission-and-waits-for-inflight-calls
  (let [entered [(promise) (promise)] fail-now (promise) release (promise) calls (atom [])
        handle (run/start!
                {:name "join-on-failure"}
                (fn [ctx]
                  (task/map! ctx {:concurrency 2}
                             (fn [ctx n]
                               (task/run! ctx {:key n}
                                          (fn [_]
                                            (swap! calls conj n)
                                            (deliver (nth entered n) true)
                                            (if (zero? n)
                                              (do @fail-now (throw (ex-info "planned failure" {:item n})))
                                              (do @release :settled))))) [0 1 2])))]
    (try
      (doseq [ready entered] (is (= true (deref ready 5000 ::missing))))
      (deliver fail-now true)
      (wait-for #(some (fn [record] (= :failed (:status record)))
                       (vals (:tasks (run/snapshot handle)))))
      (is (= :pending (:status (run/await handle 0))))
      (deliver release true)
      (is (= :failed (:status (collect handle))))
      (is (= #{0 1} (set @calls)))
      (is (= #{:failed :completed} (set (map :status (vals (:tasks @handle))))))
      (finally (deliver fail-now true) (deliver release true) (run/cancel! handle)))))

(deftest host-control-flow-can-recover-from-a-task-error
  (let [result (run/run! {:name "recover"}
                         (fn [ctx]
                           (try (task/run! ctx {:key :failure} (fn [_] (throw (ex-info "no" {}))))
                                (catch Exception _ :recovered))))]
    (is (= :completed (:status result)))
    (is (= :recovered (:value result)))
    (is (= :failed (:status (first (vals (:tasks result))))))))

(deftest cancellation-before-hook-registration-is-not-lost
  (let [entered (promise) release (promise) calls (atom 0)
        handle (run/start! {:name "cancel-race"}
                           (fn [ctx]
                             (deliver entered true)
                             @release
                             (run/on-cancel! ctx #(swap! calls inc))
                             (run/check! ctx)))]
    (try
      (is (= true (deref entered 5000 ::missing)))
      (is (true? (run/cancel! handle)))
      (is (false? (run/cancel! handle)))
      (deliver release true)
      (is (= :cancelled (:status (collect handle))))
      (is (= 1 @calls))
      (is (= @handle (run/snapshot handle)))
      (finally (deliver release true) (run/cancel! handle)))))

(deftest cancellation-hooks-are-removed-or-invoked-once-and-errors-do-not-block-others
  (let [entered (promise) release (promise) removed (atom 0) called (atom 0)
        handle (run/start! {:name "hooks"}
                           (fn [ctx]
                             ((run/on-cancel! ctx #(swap! removed inc)))
                             (run/on-cancel! ctx #(throw (ex-info "hook failed" {})))
                             (run/on-cancel! ctx #(swap! called inc))
                             (deliver entered true)
                             @release
                             (run/check! ctx)))]
    (try
      (is (= true (deref entered 5000 ::missing)))
      (run/cancel! handle)
      (is (zero? @removed))
      (is (= 1 @called))
      (is (= 1 (count (filter #(= :run/cancel-hook-failed (:type %))
                              (:events (run/events handle))))))
      (deliver release true)
      (is (= :cancelled (:status (collect handle))))
      (finally (deliver release true) (run/cancel! handle)))))

(deftest workflow-gates-accept-an-exact-choice-once
  (let [handle (run/start! {:name "gate"}
                           #(run/gate! % {:message "Publish?" :choices ["publish" "keep-draft"]}))]
    (try
      (let [approval (wait-for #(first (vals (:approvals (run/snapshot handle)))))]
        (is (= :pending (:status approval)))
        (is (= :invalid-input (:kind (error-data #(run/respond! handle (:id approval) "yes")))))
        (is (true? (run/respond! handle (:id approval) "keep-draft")))
        (is (nil? (run/respond! handle (:id approval) "keep-draft")))
        (is (= "keep-draft" (:value (collect handle))))
        (is (= :answered (get-in @handle [:approvals (:id approval) :status]))))
      (finally (run/cancel! handle)))))

(deftest cancellation-settles-a-pending-gate
  (let [handle (run/start! {:name "cancel-gate"}
                           #(run/gate! % {:message "Continue?" :choices ["yes" "no"]}))]
    (try
      (let [approval (wait-for #(first (vals (:approvals (run/snapshot handle)))))]
        (run/cancel! handle)
        (is (= :cancelled (:status (collect handle))))
        (is (= :cancelled (get-in @handle [:approvals (:id approval) :status])))
        (is (nil? (run/respond! handle (:id approval) "yes"))))
      (finally (run/cancel! handle)))))

(deftest saved-events-and-artifacts-ignore-repl-print-limits
  (with-directory
    (fn [directory]
      (let [value {:items [1 2 3] :nested {:text "λ\nresponse"}}
            handle (binding [*print-length* 1 *print-level* 1]
                     (run/start! {:name "journal" :journal-dir directory}
                                 (fn [ctx] (run/artifact! ctx "../human label" value))))
            result (collect handle)
            artifact (:value result)
            events (:events (run/events handle 0 10000))
            first-page (run/events handle 0 1)]
        (is (= :completed (:status result)))
        (is (= value (edn/read-string (slurp (:path artifact)))))
        (is (str/starts-with? (:path artifact) (str directory "/" (:id result) "/artifacts/")))
        (is (= events (run/read-events (:journal result))))
        (is (= (vec (range 1 (inc (count events)))) (mapv :cursor events)))
        (is (:more? first-page))
        (is (= 1 (:next-cursor first-page)))
        (is (= :run/finished (:type (peek events))))
        (is (= {:events [] :next-cursor (:cursor result) :more? false}
               (run/events handle (:cursor result) 10)))
        (spit (io/file directory "broken.edn") "{:cursor 1")
        (is (thrown? Exception (run/read-events (str directory "/broken.edn"))))))))

(deftest final-journal-failure-still-settles-the-original-handle
  (with-directory
    (fn [directory]
      (let [handle (run/start! {:name "broken-journal" :journal-dir directory}
                               (fn [ctx]
                                 (let [file (io/file directory (:run-id ctx) "events.edn")]
                                   (.delete file)
                                   (.mkdir file))
                                 :body-finished))
            result (collect handle)]
        (is (= :failed (:status result)))
        (is (= :body-finished (:value result)))
        (is (map? (:journal-error result)))
        (is (= result (run/snapshot handle)))))))

(deftest finished-contexts-and-runtime-resources-cannot-be-reused-as-data
  (let [saved (promise)
        handle (run/start! {:name "scope"}
                           (fn [ctx] (deliver saved ctx) :done))]
    (collect handle)
    (is (= :run-finished (:kind (error-data #(task/run! @saved {:key :late} (fn [_] :bad))))))
    (is (= :run-finished (:kind (error-data #(run/emit! @saved :late {})))))
    (is (= :failed (:status (run/run! {:name "no-context-as-result"} identity))))
    (is (= :failed (:status (run/run! {:name "no-function-as-result"} (fn [_] (fn [] nil))))))))

(deftest completed-child-scope-cannot-register-late-cancellation-hooks
  (let [child (promise) called (atom 0)
        result (run/run! {:name "closed-child"}
                          (fn [ctx]
                            (task/run! ctx {:key :child} (fn [ctx] (deliver child ctx) :done))
                            (run/on-cancel! @child #(swap! called inc))))]
    (is (= :failed (:status result)))
    (is (= :task-finished (get-in result [:error :data :kind])))
    (is (zero? @called))))

(deftest unjoined-host-threads-do-not-produce-a-false-success-or-late-mutations
  (let [entered (promise) release (promise) child (promise)
        handle (run/start!
                {:name "unjoined"}
                (fn [ctx]
                  (deliver child (process/daemon! "unjoined-fixture"
                                                  #(task/run! ctx {:key :orphan}
                                                              (fn [_] (deliver entered true) @release))))
                  @entered
                  :returned))]
    (try
      (let [result (collect handle)]
        (is (= :failed (:status result)))
        (is (= :unjoined-tasks (get-in result [:error :data :kind])))
        (is (= :unknown (:status (first (vals (:tasks result))))))
        (deliver release :late)
        (is (map? (deref @child 5000 ::missing)))
        (is (= result (run/snapshot handle))))
      (finally (deliver release nil) (run/cancel! handle)))))

(deftest agent-task-preserves-both-provider-results
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {"text" "provider answer"}]
      (let [result (run/run! {:name "agent-task"}
                             #(task/agent! % {:key provider} (fixture/request provider cwd)
                                           {:binary fixture/fixture-binary}))]
        (is (= :completed (:status result)))
        (is (= :completed (get-in result [:value :status])))
        (is (= "provider answer" (get-in result [:value :text])))
        (is (= provider (get-in result [:value :provider])))))))

(deftest agent-task-cancellation-stops-the-owned-synthetic-turn
  (fixture/with-fixture [cwd {"mode" "gated"}]
    (let [handle (run/start! {:name "agent-cancel"}
                             #(task/agent! % {:key :codex} (fixture/request :codex cwd)
                                           {:binary fixture/fixture-binary}))]
      (try
        (fixture/wait-ready! cwd)
        (run/cancel! handle)
        (let [result (collect handle)
              task (first (vals (:tasks result)))]
          (is (= :cancelled (:status result)))
          (is (= :cancelled (:status task)))
          (is (= :cancelled (get-in task [:error :data :body-value :status])))
          (is (false? (get-in task [:error :data :body-value :native :process :alive?]))))
        (finally (run/cancel! handle))))))

(deftest provider-failure-remains-data-for-the-workflow-to-judge
  (doseq [provider [:claude :codex]]
    (fixture/with-fixture [cwd {"mode" "native-failure"}]
      (let [result (run/run! {:name "native-failure"}
                             #(task/agent! % {:key provider} (fixture/request provider cwd)
                                           {:binary fixture/fixture-binary}))]
        (is (= :completed (:status result)))
        (is (= :failed (get-in result [:value :status])))
        (is (= :completed (:status (first (vals (:tasks result))))))))))

(deftest broken-journal-does-not-prevent-owned-cancellation
  (with-directory
    (fn [directory]
      (let [ready (promise) release (promise) hooks (atom 0)
            handle (run/start! {:name "broken-cancel" :journal-dir directory}
                     (fn [ctx]
                       (run/on-cancel! ctx #(do (swap! hooks inc) (deliver release true)))
                       (deliver ready true)
                       @release
                       (run/check! ctx)))]
        (try
          (is (= true (deref ready 5000 ::missing)))
          (let [journal (io/file (:journal (run/snapshot handle)))]
            (is (.delete journal))
            (is (.mkdir journal)))
          (is (= true (try (run/cancel! handle) (catch Exception _ :threw))))
          (is (= 1 @hooks))
          (is (:cancel-requested? (run/snapshot handle)))
          (deliver release true)
          (let [result (collect handle)]
            (is (= :cancelled (:status result)))
            (is (map? (:journal-error result))))
          (finally (deliver release true)))))))

(deftest broken-journal-cleanup-preserves-primary-task-error
  (with-directory
    (fn [directory]
      (let [result (run/run! {:name "broken-task" :journal-dir directory}
                     (fn [ctx]
                       (task/run! ctx {:key :work}
                         (fn [_]
                           (let [file (io/file directory (:run-id ctx) "events.edn")]
                             (.delete file) (.mkdir file))
                           (throw (ex-info "primary task error" {:kind :primary}))))))]
        (is (= :failed (:status result)))
        (is (= :primary (get-in result [:error :data :kind])))
        (is (= :failed (:status (first (vals (:tasks result))))))
        (is (= :primary (get-in (first (vals (:tasks result))) [:error :data :kind])))
        (is (map? (:journal-error result)))))))

(deftest broken-terminal-journal-keeps-completed-task-value
  (with-directory
    (fn [directory]
      (let [result (run/run! {:name "completed-task" :journal-dir directory}
                     (fn [ctx]
                       (task/run! ctx {:key :work}
                         (fn [_]
                           (let [file (io/file directory (:run-id ctx) "events.edn")]
                             (.delete file) (.mkdir file))
                           :actual-value))))]
        (is (= :failed (:status result)))
        (is (= :actual-value (:value result)))
        (is (= :completed (:status (first (vals (:tasks result))))))
        (is (= :actual-value (:value (first (vals (:tasks result))))))
        (is (map? (:journal-error result)))))))

(deftest broken-journal-gate-cleanup-keeps-cancellation
  (with-directory
    (fn [directory]
      (let [handle (run/start! {:name "broken-gate" :journal-dir directory}
                     #(run/gate! % {:message "Continue?" :choices ["yes" "no"]}))]
        (try
          (let [approval (wait-for #(first (vals (:approvals (run/snapshot handle)))))
                file (io/file (:journal (run/snapshot handle)))]
            (.delete file) (.mkdir file)
            (is (true? (run/cancel! handle)))
            (let [result (collect handle)]
              (is (= :cancelled (:status result)))
              (is (= :cancelled (get-in result [:approvals (:id approval) :status])))
              (is (map? (:journal-error result)))))
          (finally (run/cancel! handle)))))))
