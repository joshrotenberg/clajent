(ns clajent.schedule-test
  (:require [clajent.run :as run]
            [clajent.internal.process :as process]
            [clajent.run-test :refer [collect wait-for]]
            [clajent.schedule :as schedule]
            [clajent.tools-test-support :refer [with-directory error-data]]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

(deftest creation-and-registration-are-passive-and-once-is-once
  (let [clock (atom 99) calls (atom [])
        scheduler (schedule/create {:clock #(deref clock)
                                    :handlers {:work (fn [_ input] (swap! calls conj input) input)}})]
    (try
      (schedule/add! scheduler {:id :one :task :work :at-ms 100 :input {:issue 101}})
      (is (empty? @calls))
      (is (false? (:timer-enabled? (schedule/snapshot scheduler))))
      (is (= [] (schedule/tick! scheduler)))
      (reset! clock 100)
      (is (= [:started] (mapv :action (schedule/tick! scheduler))))
      (is (= {:issue 101} (:value (collect (schedule/run-handle scheduler :one)))))
      (is (= [] (schedule/tick! scheduler)))
      (is (= [{:issue 101}] @calls))
      (is (false? (get-in (schedule/snapshot scheduler) [:schedules :one :active?])))
      (is (= :invalid-input (:kind (error-data #(schedule/resume! scheduler :one)))))
      (finally (schedule/close! scheduler {:cancel? true})))))

(deftest interval-skips-overlap-and-coalesces-missed-occurrences
  (let [clock (atom 100) release (promise) calls (atom 0)
        scheduler (schedule/create {:clock #(deref clock)
                                    :handlers {:work (fn [_ _] (swap! calls inc) @release)}})]
    (try
      (schedule/add! scheduler {:id :repeat :task :work :at-ms 100 :every-ms 100})
      (schedule/tick! scheduler)
      (wait-for #(when (= 1 @calls) true))
      (reset! clock 550)
      (is (= [{:id :repeat :action :skipped :occurrences 4}] (schedule/tick! scheduler)))
      (is (= 1 @calls))
      (is (= 600 (get-in (schedule/snapshot scheduler) [:schedules :repeat :next-at-ms])))
      (deliver release :done)
      (collect (schedule/run-handle scheduler :repeat))
      (reset! clock 1050)
      (let [receipts (schedule/tick! scheduler)]
        (is (= [:started] (mapv :action receipts)))
        (is (= 4 (:coalesced (first receipts)))))
      (collect (schedule/run-handle scheduler :repeat))
      (is (= [] (schedule/tick! scheduler)))
      (is (= 2 @calls))
      (is (= 1100 (get-in (schedule/snapshot scheduler) [:schedules :repeat :next-at-ms])))
      (is (= 8 (get-in (schedule/snapshot scheduler) [:schedules :repeat :skipped-count])))
      (finally (deliver release :done) (schedule/close! scheduler {:cancel? true})))))

(deftest failed-runs-pause-until-explicit-resume
  (let [clock (atom 0) calls (atom 0)
        scheduler (schedule/create {:clock #(deref clock)
                                    :handlers {:work (fn [_ _]
                                                       (if (= 1 (swap! calls inc))
                                                         (throw (ex-info "review needed" {})) :ok))}})]
    (try
      (schedule/add! scheduler {:id :repeat :task :work :at-ms 0 :every-ms 10})
      (schedule/tick! scheduler)
      (is (= :failed (:status (collect (schedule/run-handle scheduler :repeat)))))
      (reset! clock 20)
      (is (= [] (schedule/tick! scheduler)))
      (is (= 1 @calls))
      (is (true? (get-in (schedule/snapshot scheduler) [:schedules :repeat :attention?])))
      (schedule/resume! scheduler :repeat)
      (schedule/tick! scheduler)
      (is (= :ok (:value (collect (schedule/run-handle scheduler :repeat)))))
      (is (= 2 @calls))
      (finally (schedule/close! scheduler {:cancel? true})))))

(deftest explicit-resume-collects-a-previously-unobserved-failure-first
  (let [calls (atom 0)
        scheduler (schedule/create {:clock (constantly 0)
                                    :handlers {:work (fn [_ _] (swap! calls inc) (throw (ex-info "failure" {})))}})]
    (try
      (schedule/add! scheduler {:id :work :task :work :at-ms 0 :every-ms 10})
      (schedule/tick! scheduler)
      (collect (schedule/run-handle scheduler :work))
      (is (true? (:enabled? (schedule/resume! scheduler :work))))
      (is (= 1 @calls))
      (finally (schedule/close! scheduler)))))

(deftest concurrent-ticks-never-admit-the-same-occurrence-twice
  (let [release (promise) calls (atom 0)
        scheduler (schedule/create {:clock (constantly 0)
                                    :handlers {:work (fn [_ _] (swap! calls inc) @release)}})]
    (try
      (schedule/add! scheduler {:id :work :task :work :at-ms 0 :every-ms 1})
      (let [ticks (mapv (fn [_] (process/daemon! "concurrent-tick" #(schedule/tick! scheduler))) (range 10))
            receipts (mapcat :value (mapv #(deref % 5000 ::pending) ticks))]
        (is (= 1 (count (filter #(= :started (:action %)) receipts))))
        (wait-for #(when (= 1 @calls) true))
        (is (= 1 @calls)))
      (finally
        (deliver release :done)
        (when-let [handle (schedule/run-handle scheduler :work)] (collect handle))
        (schedule/close! scheduler)))))

(deftest pause-affects-future-admission-and-close-keeps-original-handles
  (let [clock (atom 0) release (promise)
        scheduler (schedule/create {:clock #(deref clock) :handlers {:work (fn [_ _] @release)}})]
    (try
      (schedule/add! scheduler {:id :work :task :work :at-ms 0 :every-ms 1})
      (schedule/tick! scheduler)
      (let [handle (schedule/run-handle scheduler :work)]
        (schedule/pause! scheduler :work)
        (reset! clock 100)
        (is (= [] (schedule/tick! scheduler)))
        (is (false? (:cancel-requested? (run/snapshot handle))))
        (is (true? (schedule/close! scheduler)))
        (is (false? (schedule/close! scheduler)))
        (is (= :scheduler-closed (:kind (error-data #(schedule/tick! scheduler)))))
        (deliver release :kept)
        (is (= :kept (:value (collect handle))))
        (is (identical? handle (schedule/run-handle scheduler :work)))
        (is (false? (get-in (schedule/snapshot scheduler) [:schedules :work :active?]))))
      (finally (deliver release :kept) (schedule/close! scheduler {:cancel? true})))))

(deftest close-can-request-cancellation-of-a-run-waiting-for-input
  (let [scheduler (schedule/create {:clock (constantly 0)
                                    :handlers {:work (fn [ctx _]
                                                       (run/gate! ctx {:message "Continue?" :choices ["yes" "no"]}))}})]
    (schedule/add! scheduler {:id :work :task :work :at-ms 0})
    (schedule/tick! scheduler)
    (let [handle (schedule/run-handle scheduler :work)]
      (wait-for #(seq (:approvals (run/snapshot handle))))
      (schedule/close! scheduler {:cancel? true})
      (is (= :cancelled (:status (collect handle))))
      (is (true? (:closed? (schedule/snapshot scheduler)))))))

(deftest launch-failure-is-retained-and-never-retried-implicitly
  (with-directory
    (fn [directory]
      (let [path (str directory "/not-a-directory") calls (atom 0)
            _ (spit path "fixture")
            scheduler (schedule/create {:clock (constantly 0) :journal-dir path
                                        :handlers {:work (fn [_ _] (swap! calls inc))}})]
        (try
          (schedule/add! scheduler {:id :work :task :work :at-ms 0 :every-ms 10})
          (is (= [:launch-failed] (mapv :action (schedule/tick! scheduler))))
          (is (= [] (schedule/tick! scheduler)))
          (is (zero? @calls))
          (is (nil? (schedule/run-handle scheduler :work)))
          (is (true? (get-in (schedule/snapshot scheduler) [:schedules :work :attention?])))
          (is (.isFile (io/file path)))
          (finally (schedule/close! scheduler)))))))

(deftest optional-timer-has-an-explicit-lifecycle
  (let [seen (promise)
        scheduler (schedule/create {:handlers {:work (fn [_ _] (deliver seen true) :done)}})]
    (try
      (schedule/add! scheduler {:id :work :task :work :at-ms 0})
      (is (true? (schedule/start! scheduler {:poll-ms 5})))
      (is (nil? (schedule/start! scheduler {:poll-ms 5})))
      (is (= true (deref seen 5000 ::missing)))
      (is (= :done (:value (collect (schedule/run-handle scheduler :work)))))
      (is (true? (schedule/stop! scheduler)))
      (is (false? (:timer-enabled? (schedule/snapshot scheduler))))
      (is (nil? (schedule/stop! scheduler)))
      (finally (schedule/close! scheduler {:cancel? true})))))

(deftest clock-errors-stop-the-timer-with-visible-facts
  (let [scheduler (schedule/create {:clock #(throw (ex-info "clock failure" {:fixture true}))
                                    :handlers {}})]
    (try
      (schedule/start! scheduler {:poll-ms 1})
      (wait-for #(:timer-error (schedule/snapshot scheduler)))
      (wait-for #(when-not (:timer-enabled? (schedule/snapshot scheduler)) true))
      (is (= "clock failure" (get-in (schedule/snapshot scheduler) [:timer-error :message])))
      (finally (schedule/close! scheduler)))))

(deftest invalid-schedules-never-start-a-handler
  (let [calls (atom 0)
        scheduler (schedule/create {:clock (constantly 0) :handlers {:work (fn [_ _] (swap! calls inc))}})]
    (try
      (doseq [options [{:id :x :task :missing :at-ms 0}
                       {:id :x :task :work :at-ms -1}
                       {:id :x :task :work :at-ms 0 :every-ms 0}
                       {:id :x :task :work :at-ms 0 :enabled? nil}
                       {:id :x :task :work :at-ms 0 :cron "* * * * *"}]]
        (is (= :invalid-input (:kind (error-data #(schedule/add! scheduler options))))))
      (is (zero? @calls))
      (is (= {} (:schedules (schedule/snapshot scheduler))))
      (finally (schedule/close! scheduler)))))

(deftest close-attempts-every-cancellation-and-retains-failures
  (let [release (promise) calls (atom 0) original run/cancel!
        scheduler (schedule/create {:clock (constantly 0)
                                    :handlers {:work (fn [_ _] @release)}})]
    (try
      (doseq [id [:a :b]] (schedule/add! scheduler {:id id :task :work :at-ms 0}))
      (schedule/tick! scheduler)
      (with-redefs [run/cancel! (fn [handle]
                                 (if (= 1 (swap! calls inc))
                                   (throw (ex-info "one cancellation failed" {:fixture true}))
                                   (original handle)))]
        (is (= true (try (schedule/close! scheduler {:cancel? true})
                        (catch Exception _ :threw)))))
      (is (= 2 @calls))
      (is (= 1 (count (:cancel-errors (schedule/snapshot scheduler)))))
      (is (= "one cancellation failed"
             (get-in (schedule/snapshot scheduler) [:cancel-errors 0 :error :message])))
      (finally
        (deliver release :done)
        (doseq [id [:a :b]]
          (when-let [handle (schedule/run-handle scheduler id)]
            (original handle) (collect handle)))
        (schedule/close! scheduler)))))

(deftest successful-launch-and-timer-restart-clear-stale-errors
  (with-directory
    (fn [directory]
      (let [path (str directory "/journal") _ (spit path "fixture")
            clock (atom 0)
            scheduler (schedule/create {:clock #(deref clock) :journal-dir path
                                        :handlers {:work (fn [_ _] :done)}})]
        (try
          (schedule/add! scheduler {:id :work :task :work :at-ms 0 :every-ms 10})
          (is (= [:launch-failed] (mapv :action (schedule/tick! scheduler))))
          (is (.delete (io/file path)))
          (schedule/resume! scheduler :work)
          (is (= [:started] (mapv :action (schedule/tick! scheduler))))
          (collect (schedule/run-handle scheduler :work))
          (is (not (contains? (get-in (schedule/snapshot scheduler) [:schedules :work]) :error)))
          (reset! clock -1)
          (schedule/start! scheduler {:poll-ms 1})
          (wait-for #(:timer-error (schedule/snapshot scheduler)))
          (wait-for #(not (:timer-enabled? (schedule/snapshot scheduler))))
          (reset! clock 0)
          (schedule/start! scheduler {:poll-ms 1})
          (is (not (contains? (schedule/snapshot scheduler) :timer-error)))
          (finally (schedule/close! scheduler {:cancel? true})))))))
