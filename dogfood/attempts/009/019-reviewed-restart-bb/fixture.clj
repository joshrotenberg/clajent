(ns dogfood.schedule-restart-fixture
  "Synthetic child process for the controlled owner-exit proof; passive load."
  (:require [clajent.schedule :as schedule] [clajent.run :as run] [clajent.history :as history]
            [clojure.java.io :as io] [clojure.edn :as edn]))
(defn save [path value] (spit path (pr-str value) :encoding "UTF-8"))
(defn -main [phase root]
  (let [checkpoint (str root "/checkpoint.edn") runtime (if (System/getProperty "babashka.version") :bb :jvm)]
    (case phase
      "write"
      (let [entered (promise) blocked (promise)
            s (schedule/create {:clock (constantly 0)
                                :handlers {:active (fn [_ _] (deliver entered true) @blocked)
                                           :finished (fn [_ input] input)
                                           :failed (fn [_ _] (throw (ex-info "retained failure" {:payload (vec (repeat 10001 nil))})))
                                           :waiting (fn [_ _] :not-due)}})]
        (schedule/add! s {:id :active :task :active :input {:fixture :only} :at-ms 0 :every-ms 10})
        (schedule/add! s {:id :finished :task :finished :input {:value 7} :at-ms 0})
        (schedule/add! s {:id :failed :task :failed :input nil :at-ms 0})
        (schedule/add! s {:id :waiting :task :waiting :input nil :at-ms 1000})
        (schedule/tick! s)
        (assert (= true (deref entered 5000 :missing)))
        (let [result (run/await (schedule/run-handle s :finished) 5000)]
          (assert (= :completed (:status result)))
          (history/publish! (history/store {:root (str root "/terminal-history")}) (history/run-record result)))
        (let [failed (run/await (schedule/run-handle s :failed) 5000)]
          (assert (= :failed (:status failed)))
          (assert (= 10001 (count (get-in failed [:error :data :payload]))))
          (history/publish! (history/store {:root (str root "/terminal-history")}) (history/run-record failed)))
        (let [d (schedule/checkpoint s)]
          (schedule/save! d checkpoint)
          (save (str root "/before.edn") {:phase :old-owner :snapshot (schedule/snapshot s) :checkpoint d})
          (assert (= #{:unknown :terminal :never-started} (set (map :state (:schedules (schedule/reconcile d)))))))
        ;; This child owns only the blocked synthetic daemon. Exit its process
        ;; without settling it: no live original app/provider/controller is touched.
        (prn {:phase :write :runtime runtime :active-at-exit? true}))
      "read"
      (let [calls (atom 0) starts (atom 0) d (schedule/read-file checkpoint)
            before (edn/read-string (slurp (str root "/before.edn")))
            _ (assert (= d (:checkpoint before)))
            finished (first (filter #(= :finished (:id %)) (:schedules d)))
            envelope (history/read-record (history/store {:root (str root "/terminal-history")}) (:last-run-id finished))
            _ (assert (= :workflow (:kind envelope)))
            failed (first (filter #(= :failed (:id %)) (:schedules d)))
            failed-envelope (history/read-record (history/store {:root (str root "/terminal-history")}) (:last-run-id failed))
            _ (assert (= 10001 (count (get-in failed-envelope [:result :error :data :payload]))))
            results {:finished (:result envelope) :failed (:result failed-envelope)}
            report (schedule/reconcile d {:results results})
            handlers (zipmap [:active :finished :failed :waiting] (repeat (fn [_ _] (swap! calls inc) :unexpected)))
            s (with-redefs [run/start! (fn [& _] (swap! starts inc) (throw (ex-info "Unexpected restored launch" {})))]
                (let [s (schedule/restore d {:handlers handlers :clock (constantly 100) :results results})]
                  (assert (= [] (schedule/tick! s)))
                  s))]
        (try
          (assert (every? #(and (false? (:enabled? %)) (false? (:active? %))) (vals (:schedules (schedule/snapshot s)))))
          (assert (false? (:timer-enabled? (schedule/snapshot s))))
          (assert (= :unknown (get-in (schedule/snapshot s) [:schedules :active :recovery :state])))
          (try (schedule/resume! s :active {:missed :coalesce})
               (assert false "Unknown outcome admitted without acknowledgement")
               (catch clojure.lang.ExceptionInfo e (assert (= :invalid-input (:kind (ex-data e))))))
          (schedule/resume! s :active {:missed :skip :acknowledge-unknown? true})
          (assert (= 110 (get-in (schedule/snapshot s) [:schedules :active :next-at-ms])))
          (assert (= [] (schedule/tick! s)))
          (assert (zero? @calls)) (assert (zero? @starts))
          (assert (= :checkpoint-summary (get-in (schedule/checkpoint s) [:schedules 1 :last-run :error :data-omitted])))
          (schedule/save! (schedule/checkpoint s) (str root "/after.edn"))
          (assert (= :unknown (-> (schedule/read-file (str root "/after.edn")) schedule/reconcile :schedules first :state)))
          (save (str root "/after-manifest.edn") {:phase :new-owner :snapshot (schedule/snapshot s) :report report
                                                   :handler-calls @calls :run-starts @starts})
          (prn {:phase :read :runtime runtime
                :passive? true :handler-calls @calls :run-starts @starts :unknown-preserved? true :selected-terminal-history-match? true :bounded-diagnostic-history-match? true})
          (finally (schedule/close! s))))
      (throw (ex-info "Unknown fixture phase" {})))
    (shutdown-agents)))
