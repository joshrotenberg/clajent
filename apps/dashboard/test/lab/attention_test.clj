(ns lab.attention-test
  (:require [clojure.test :refer [deftest is]]
            [lab.attention :as attention]
            [lab.dashboard :as dashboard]
            [lab.project-lead :as lead]
            [electric-starter-app.main :as ui]))

(deftest lead-failure-is-one-project-notice-without-inventing-work
  (let [project (-> (lead/new-project)
                    (update :lead assoc :phase :attention :last-error "Saved lead turn failed."
                            :cycles-completed 3 :cycle-limit 3))
        entry (first (attention/entries project))]
    (is (= 1 (count (attention/entries project))))
    (is (= :lead (:kind entry)))
    (is (= :inspection (:reason entry)))
    (is (.contains (:summary entry) "Saved lead turn failed."))
    (is (.contains (:summary entry) "all of its cycles"))
    (is (= "#/p/dashboard/lead" (ui/attention-href "dashboard" entry)))
    (is (not (contains? entry :item)))
    (is (= 1 (count (ui/attention-pairs {:projects [project]})))))
  (is (= "Project lead needs inspection"
         (:title (attention/lead-notice (assoc (lead/new-project) :lead {:phase :attention}))))))

(deftest cap-needs-attention-only-for-unfinished-idle-work
  (let [project (update (lead/new-project) :lead assoc :cycles-completed 3 :cycle-limit 3)]
    (is (= :trial-limit (:reason (attention/lead-notice project))))
    (is (nil? (attention/lead-notice (update project :lead assoc :active? true :cycles-completed 2))))
    (is (nil? (attention/lead-notice (assoc-in project [:lead :active?] true))))
    (is (nil? (attention/lead-notice (assoc project :backlog []))))
    (is (nil? (attention/lead-notice (update project :backlog #(mapv (fn [task] (assoc task :status :done)) %)))))
    (is (nil? (attention/lead-notice (assoc-in project [:lead :cycle-limit] nil)))))
  (is (empty? (attention/entries (lead/new-project))))
  (is (empty? (attention/entries (assoc-in (lead/new-project) [:lead :pause-requested?] true))))
  (is (nil? (attention/lead-notice {:items []}))))

(deftest work-item-attention-retains-its-route-and-identity
  (let [project (dashboard/project-by-id dashboard/initial-state "release")
        entry (first (attention/entries project))
        with-lead (assoc project :lead {:phase :attention :last-error "Needs inspection."})
        entries (attention/entries with-lead)]
    (is (= :item (:kind entry)))
    (is (= (first (dashboard/attention-items project)) (:item entry)))
    (is (= "#/p/release/i/release-rollout" (ui/attention-href "release" entry)))
    (is (= [:lead :item] (mapv :kind entries)))
    (is (= 2 (count (set (map :key entries)))))
    (is (= 2 (count (ui/attention-pairs dashboard/initial-state))))))

(deftest lead-links-preserve-project-routing-and-request-focus
  (let [route (ui/parse-hash "#/p/dashboard/lead")
        resolved (ui/resolve-route {:projects [(lead/new-project)]} route)]
    (is (= {:view :project :project-id "dashboard" :focus-lead? true} route))
    (is (= :project (:view resolved)))
    (is (:focus-lead? resolved))
    (is (= "dashboard" (get-in resolved [:project :id])))
    (is (= :not-found (:view (ui/resolve-route {:projects []} route)))))
  (is (= {:view :item :project-id "release" :item-id "release-rollout"}
         (ui/parse-hash "#/p/release/i/release-rollout"))))
