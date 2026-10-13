(ns lab.dashboard
  (:require [clojure.string :as str]))

(defn item [id title status owner summary detail & [options]]
  (merge {:id id :title title :status status :owner owner
          :summary summary :detail detail :needs-user? false
          :updated-label "Earlier today" :choices [] :resolution nil
          :history [{:id (str id "-created") :label "Earlier today"
                     :text (str owner " picked up this work. " summary)}]}
         options))

(def initial-state
  {:projects
   [{:id "release" :name "Release readiness" :color "teal"
     :description "Bring the next release across the finish line."
     :goal "Ship a small, well-tested release with a clear rollout decision."
     :updated-label "A moment ago"
     :agents [{:id "release-claude" :provider "Claude" :assignment "Investigating release risks"}
              {:id "release-codex" :provider "Codex" :assignment "Checking the upgrade path"}]
     :items
     [(item "release-audit" "Dependency audit complete" :done "Claude"
            "No new critical findings in the release dependencies."
            "The simulated audit covered direct dependencies and the packages changed in this release. Two maintenance updates were recorded for a later cycle.")
      (item "release-tests" "Regression checks are green" :done "Codex"
            "Core workflows passed the focused regression suite."
            "Sign-in, project creation, and exports passed in the demo fixture. This is example evidence, not a real test run.")
      (item "release-upgrade" "Verify upgrade and rollback" :in-progress "Codex"
            "Checking the migration against a representative workspace."
            "Compare the workspace before and after upgrade, then verify that the documented rollback restores the previous schema.")
      (item "release-notes" "Draft the rollout note" :next "Claude"
            "Prepare a concise customer-facing explanation of the changes."
            "The draft should include the scope, known limitations, and where to report an issue. Publishing is outside this demo.")
      (item "release-rollout" "Choose the rollout size" :decision "You"
            "Start with a small cohort or make the release available to everyone?"
            "The team recommends a small first cohort while the upgrade path gets more real-world coverage. Either choice records your decision in this simulated workspace."
            {:needs-user? true
             :choices [{:id "small" :label "Start with a small cohort"
                        :detail "Collect feedback before expanding availability. Recommended."}
                       {:id "all" :label "Make it available to everyone"
                        :detail "Proceed with a broad rollout after the remaining checks."}]})
      (item "release-fixture" "Waiting for the staging fixture" :blocked "Claude"
            "Codex is rebuilding the fixture; no action needed from you."
            "The older fixture does not exercise the new migration. This blocker is owned by the team and does not currently need a human decision.") ]}
    {:id "search" :name "Search quality" :color "blue"
     :description "Make everyday searches find the right thing faster."
     :goal "Improve the most common failed searches and document the evidence."
     :updated-label "A few minutes ago"
     :agents [{:id "search-claude" :provider "Claude" :assignment "Reviewing failure patterns"}
              {:id "search-codex" :provider "Codex" :assignment "Testing ranking changes"}]
     :items
     [(item "search-baseline" "Baseline evaluation captured" :done "Codex"
            "A repeatable set of queries is ready for comparison."
            "The example evaluation contains exact matches, abbreviations, and misspellings. Its results are fixtures for exploring this dashboard.")
      (item "search-ranking" "Compare two ranking adjustments" :in-progress "Codex"
            "Checking whether exact title matches should rank higher."
            "Compare ranking variants on the same query set and retain the individual examples, not just a combined score.")
      (item "search-access" "Confirm the evaluation dataset" :blocked "You"
            "The team needs your confirmation before using the proposed sample."
            "Review the example dataset scope with the team. Marking this unblocked only moves the simulated item back into the upcoming queue; it grants no real data access."
            {:needs-user? true})
      (item "search-review" "Review the ambiguous queries" :next "Claude"
            "Separate ranking problems from unclear user intent."
            "Write down the expected result for each ambiguous query so the evaluation has an understandable target.")
      (item "search-method" "Select the tie-breaking approach" :decision "Claude"
            "The team is comparing evidence before bringing you a recommendation."
            "This decision exists but is not ready for your input. The team owns the investigation and will escalate only if the evidence leaves a product tradeoff unresolved.") ]}
    {:id "docs" :name "Getting-started guide" :color "violet"
     :description "Turn the first fifteen minutes into a smooth experience."
     :goal "Give a new user one clear path from installation to a useful result."
     :updated-label "Earlier today"
     :agents [{:id "docs-claude" :provider "Claude" :assignment "Editing the walkthrough"}]
     :items
     [(item "docs-outline" "A shorter outline is ready" :done "Claude"
            "Setup, first result, and troubleshooting now have a clear order."
            "The revised outline removes the architecture discussion from the getting-started path and links to it as optional background.")
      (item "docs-examples" "Examples have been simplified" :done "Claude"
            "Each step introduces one new idea."
            "The example guide reuses one small project throughout, so readers do not need to translate between unrelated examples.")
      (item "docs-walkthrough" "Walk through the guide from scratch" :in-progress "Claude"
            "Checking the instructions against a clean example workspace."
            "Record every assumption and missing instruction encountered in a fresh run. All activity in this prototype remains simulated.")
      (item "docs-polish" "Prepare the final editorial pass" :next "Claude"
            "Check terminology and links before handing the guide back."
            "Keep the voice direct and verify that the next action is clear at every step.")]}]
   :messages
   {:all [{:id "manager-welcome" :role :manager
           :text "Two items need you: the release rollout decision and the search dataset confirmation. The team is handling the staging fixture. Open a project to see the evidence."}]
    "release" [{:id "release-welcome" :role :manager
                :text "The regression checks are back. Codex is checking the upgrade path. Your rollout decision is the next useful input; the fixture blocker is being handled by the team."}]
    "search" [{:id "search-welcome" :role :manager
               :text "The ranking comparison is underway. Please confirm the evaluation dataset when you have a moment. We are still investigating the tie-breaking choice."}]
    "docs" [{:id "docs-welcome" :role :manager
             :text "The guide is progressing without a decision from you. The clean-workspace walkthrough is the current focus."}]}})

(defn project-by-id [state project-id]
  (some #(when (= project-id (:id %)) %) (:projects state)))

(defn item-by-id [project item-id]
  (some #(when (= item-id (:id %)) %) (:items project)))

(defn items-with-status [project status]
  (let [items (filterv #(= status (:status %)) (:items project))]
    (if (= :done status)
      (vec (sort-by #(get % :updated-order 0) > items))
      items)))

(defn attention-items [project]
  (filterv #(and (:needs-user? %) (#{:blocked :decision} (:status %))) (:items project)))

(defn workspace-attention [state]
  (vec (mapcat attention-items (:projects state))))

(defn status-label [status]
  (get {:done "Done" :in-progress "In progress" :next "Coming up"
        :blocked "Blocked" :decision "Decision"} status "Unknown"))

(defn- require-project [state project-id]
  (or (project-by-id state project-id)
      (throw (ex-info "That project is no longer available." {:project-id project-id}))))

(defn- require-item [state project-id item-id]
  (or (item-by-id (require-project state project-id) item-id)
      (throw (ex-info "That work item is no longer available." {:item-id item-id}))))

(defn- change-item [state project-id item-id f]
  (let [revision (inc (get state :revision 0))]
    (update (assoc state :revision revision) :projects
          (fn [projects]
            (mapv (fn [project]
                    (if (= project-id (:id project))
                      (-> project
                          (assoc :updated-label "Just now")
                          (update :items (fn [items]
                                           (mapv #(if (= item-id (:id %))
                                                    (assoc (f %) :updated-order revision) %) items))))
                      project)) projects)))))

(defn- record-event [item event-id text]
  (-> item
      (assoc :updated-label "Just now")
      (update :history conj {:id event-id :label "Just now" :text text})))

(defn- update-manager [state scope event-id text]
  (update-in state [:messages scope] (fnil conj [])
             {:id (str event-id "-manager") :role :manager :text text}))

(defn- status-reply [state scope]
  (let [projects (if (= :all scope) (:projects state) [(require-project state scope)])
        items (mapcat :items projects)
        working (count (filter #(= :in-progress (:status %)) items))
        done (count (filter #(= :done (:status %)) items))
        attention (count (mapcat attention-items projects))]
    (str "Demo note saved. Current snapshot: " working " in progress, " done
         " done, and " attention " needing you. This is a simulated reply; no agent was contacted.")))

(defn apply-command
  "Pure fixture transitions. event-id is supplied by the runtime, outside swap!."
  [state {:keys [action project-id item-id choice-id scope text event-id]}]
  (case action
    :reset initial-state
    :decide
    (let [item (require-item state project-id item-id)
          choice (some #(when (= choice-id (:id %)) %) (:choices item))]
      (when-not (and (= :decision (:status item)) (:needs-user? item) choice)
        (throw (ex-info "That decision is not awaiting this choice." {})))
      (-> state
          (change-item project-id item-id
                       #(-> % (assoc :status :done :needs-user? false :resolution (:label choice))
                            (record-event event-id (str "You decided: " (:label choice) "."))))
          (update-manager project-id event-id
                          (str "Decision recorded: " (:label choice) ". This updates the demo only."))))
    :unblock
    (let [item (require-item state project-id item-id)]
      (when-not (and (= :blocked (:status item)) (:needs-user? item))
        (throw (ex-info "This blocker is not awaiting your input." {})))
      (-> state
          (change-item project-id item-id
                       #(-> % (assoc :status :next :needs-user? false)
                            (record-event event-id "You marked the blocker resolved. The item is now coming up.")))
          (update-manager project-id event-id "The blocker is cleared in the demo. The work is back in the upcoming queue.")))
    :advance
    (let [project (require-project state project-id)
          active (first (items-with-status project :in-progress))
          target (or active (first (items-with-status project :next)))]
      (when-not target
        (throw (ex-info "There is no simulated work to advance. Resolve any pending items first." {})))
      (let [new-status (if active :done :in-progress)
            note (str "Simulated update: " (:title target) " is now " (str/lower-case (status-label new-status)) ".")]
        (-> state
            (change-item project-id (:id target)
                         #(-> % (assoc :status new-status) (record-event event-id note)))
            (update-manager project-id event-id note))))
    :message
    (let [body (str/trim (or text ""))]
      (when-not (or (= :all scope) (project-by-id state scope))
        (throw (ex-info "Select an existing project or the workspace conversation." {})))
      (when (or (str/blank? body) (> (count body) 2000))
        (throw (ex-info "Enter a message between 1 and 2000 characters." {})))
      (-> state
          (update-in [:messages scope] (fnil conj [])
                     {:id (str event-id "-user") :role :user :text body})
          (update-in [:messages scope] conj
                     {:id (str event-id "-ack") :role (if (some :live? (:projects state)) :system :manager)
                      :text (if (some :live? (:projects state))
                              "Note saved locally. It has not been sent to a running agent."
                              (status-reply state scope))})))
    (throw (ex-info "Unknown dashboard action." {:action action}))))

(defn revision-blocker [project item]
  (let [lead (:lead project)]
    (cond
      (:active? lead) "Wait for the current cycle to finish."
      (>= (:cycles-completed lead) (:cycle-limit lead)) "The trial cycle limit has been reached."
      (and (= :attention (:phase lead)) (not= :review-rejected (:stop-reason lead)))
      "This cycle stopped outside document review. Inspect its failure separately."
      (not (#{:accepted :rejected} (:review-status item))) "Only reviewed artifacts can be revised."
      (:revision-requested? item) "A revision is already queued."
      (not-every? #(= :completed (:status %)) (:turns project)) "Inspect failed or unknown native turns separately."
      (some #(and (= :blocked (:status %)) (not= :rejected (:review-status %))) (:items project))
      "An unreviewed blocked task needs separate inspection."
      :else nil)))
