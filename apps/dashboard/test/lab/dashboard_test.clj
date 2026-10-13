(ns lab.dashboard-test
  (:require [clojure.test :refer [deftest is testing run-tests]]
            [electric-starter-app.main :as ui]
            [lab.dashboard :as data]
            [lab.dashboard-state :as backend]
            [lab.clajent-project :as live]
            [lab.clajent-project-test]))

(deftest decisions-update-all-projections
  (let [command {:action :decide :project-id "release" :item-id "release-rollout"
                 :choice-id "small" :event-id "decision-1"}
        updated (data/apply-command data/initial-state command)
        project (data/project-by-id updated "release")
        item (data/item-by-id project "release-rollout")]
    (is (= 2 (count (data/workspace-attention data/initial-state))))
    (is (= 1 (count (data/workspace-attention updated))))
    (is (= :done (:status item)))
    (is (= "Start with a small cohort" (:resolution item)))
    (is (= "decision-1" (:id (last (:history item)))))
    (is (= 3 (count (data/items-with-status project :done))))
    (is (thrown? clojure.lang.ExceptionInfo (data/apply-command updated command)))
    (is (= (data/project-by-id data/initial-state "search")
           (data/project-by-id updated "search")))))

(deftest blocker-ownership-and-stale-commands
  (let [updated (data/apply-command data/initial-state
                                    {:action :unblock :project-id "search" :item-id "search-access"
                                     :event-id "unblock-1"})]
    (is (= :next (:status (data/item-by-id (data/project-by-id updated "search") "search-access"))))
    (is (= 1 (count (data/workspace-attention updated)))))
  (doseq [command [{:action :unblock :project-id "release" :item-id "release-fixture"}
                   {:action :decide :project-id "release" :item-id "release-rollout" :choice-id "bad"}
                   {:action :decide :project-id "search" :item-id "search-method" :choice-id "bad"}
                   {:action :advance :project-id "missing"}]]
    (is (thrown? clojure.lang.ExceptionInfo (data/apply-command data/initial-state command)))))

(deftest completed-work-follows-update-order
  (let [updated (-> data/initial-state
                    (data/apply-command {:action :decide :project-id "release" :item-id "release-rollout"
                                         :choice-id "small" :event-id "decision-2"})
                    (data/apply-command {:action :advance :project-id "release" :event-id "progress-1"}))
        completed (data/items-with-status (data/project-by-id updated "release") :done)]
    (is (= ["release-upgrade" "release-rollout"] (mapv :id (take 2 completed))))))

(deftest conversation-scopes-and-input-validation
  (let [updated (data/apply-command data/initial-state
                                    {:action :message :scope "docs" :text "  Focus on setup  " :event-id "note-1"})]
    (is (= "Focus on setup" (:text (nth (get-in updated [:messages "docs"]) 1))))
    (is (= (get-in data/initial-state [:messages :all]) (get-in updated [:messages :all])))
    (is (= 3 (count (get-in updated [:messages "docs"])))))
  (doseq [command [{:action :message :scope :all :text "  "}
                   {:action :message :scope "missing" :text "Hello"}
                   {:action :message :scope :all :text (apply str (repeat 2001 "a"))}]]
    (is (thrown? clojure.lang.ExceptionInfo (data/apply-command data/initial-state command)))))

(deftest server-rejects-fixture-command-for-real-project
  (let [rt (live/runtime {})]
    (with-redefs [backend/runtime rt backend/!state (:state rt)]
      (is (false? (:ok (backend/command! {:action :reset}))))
      (is (= (live/initial-state) @backend/!state)))))

(deftest delayed-send-keeps-newer-draft
  (let [command {:action :message :scope "release" :text "Submitted note"}]
    (reset! ui/!drafts {"release" "A newer unsent note" :all "Workspace draft"})
    (ui/handle-result! command {:ok true})
    (is (= "A newer unsent note" (get @ui/!drafts "release")))
    (swap! ui/!drafts assoc "release" "Submitted note")
    (ui/handle-result! command {:ok true})
    (is (not (contains? @ui/!drafts "release")))
    (is (= "Workspace draft" (:all @ui/!drafts)))
    (reset! ui/!drafts {})))

(defn -main [& _]
  (let [{:keys [fail error]} (run-tests 'lab.dashboard-test 'lab.clajent-project-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
