(ns clajent.recovery-example
  "Pure/passive synthetic restore; no provider or filesystem defaults."
  (:require [clajent.schedule :as schedule]))
(defn demo []
  (let [calls (atom 0) handlers {:work (fn [_ _] (swap! calls inc))}
        original (schedule/create {:handlers handlers :clock (constantly 0)})]
    (try
      (schedule/add! original {:id :later :task :work :input {:issue 101} :at-ms 0 :every-ms 10})
      (let [saved (schedule/checkpoint original)
            restored (schedule/restore saved {:handlers handlers :clock (constantly 95)})]
        (try
          (assert (= [] (schedule/tick! restored)))
          (schedule/resume! restored :later {:missed :skip})
          (assert (= [] (schedule/tick! restored)))
          (assert (zero? @calls))
          {:state :passive-restoration-verified :report (schedule/reconcile saved)
           :next-at-ms (get-in (schedule/snapshot restored) [:schedules :later :next-at-ms])
           :handler-calls @calls}
          (finally (schedule/close! restored))))
      (finally (schedule/close! original)))))
(defn -main [& _] (prn (demo)) (shutdown-agents))
