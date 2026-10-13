(ns lab.attention
  "Read-only attention entries: existing work items plus a project-level lead notice."
  (:require [clojure.string :as str]
            [lab.dashboard :as dashboard]))

(defn lead-notice [project]
  (let [{:keys [phase active? cycles-completed cycle-limit last-error]} (:lead project)
        capped? (and (integer? cycles-completed) (integer? cycle-limit)
                     (pos? cycle-limit) (>= cycles-completed cycle-limit))
        unfinished? (some #(#{:ready :working :blocked} (:status %)) (:backlog project))]
    (when (and (:lead project) (not active?))
      (cond
        (= :attention phase)
        {:key [:lead] :kind :lead :reason :inspection
         :title "Project lead needs inspection"
         :summary (str (if (str/blank? last-error) "Inspect the saved turns and artifacts before deciding what happens next." last-error)
                       (when capped? " This trial has also used all of its cycles; further work needs a new-trial decision."))}
        (and capped? unfinished?)
        {:key [:lead] :kind :lead :reason :trial-limit
         :title "Trial limit reached"
         :summary "Unfinished work remains, but this trial has used all of its cycles. Review the results and decide whether to authorize another trial."}))))

(defn entries [project]
  (into (if-let [notice (lead-notice project)] [notice] [])
        (map (fn [item] {:key [:item (:id item)] :kind :item :item item
                        :title (:title item) :summary (:summary item)}))
        (dashboard/attention-items project)))
